package at.jku.dke.task_app.sql_ddl.evaluation;

import at.jku.dke.task_app.sql_ddl.data.entities.SQLDDLAssertion;
import at.jku.dke.task_app.sql_ddl.data.entities.SQLDDLTask;
import at.jku.dke.task_app.sql_ddl.evaluation.model.assertion.AssertionResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.evaluation.EvaluationExecutionResult;
import at.jku.dke.task_app.sql_ddl.services.assertion.AssertionConditionEvaluator;
import at.jku.dke.task_app.sql_ddl.services.assertion.AssertionScriptPreprocessor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the name-independent assertion matching of {@link EvaluationService}.
 */
class EvaluationServiceAssertionTest {

    private static final String SCHEMA = """
        CREATE TABLE emp (id INT PRIMARY KEY, salary INT, bonus INT);
        """;

    private static final SQLDDLAssertion SALARY_POSITIVE = new SQLDDLAssertion(
        "salary_positive",
        "NOT EXISTS (SELECT * FROM emp WHERE salary <= 0)",
        "INSERT INTO emp VALUES (1, 100, 0);",
        "INSERT INTO emp VALUES (2, 0, 0);\nINSERT INTO emp VALUES (3, -5, 0);"
    );

    private static final SQLDDLAssertion BONUS_LIMIT = new SQLDDLAssertion(
        "bonus_limit",
        "NOT EXISTS (SELECT * FROM emp WHERE bonus > salary)",
        "INSERT INTO emp VALUES (10, 100, 100);",
        "INSERT INTO emp VALUES (11, 100, 101);"
    );

    private final EvaluationService service = new EvaluationService(
        null,
        new EvaluationDatabaseConnectionManager(),
        new SchemaMetadataExtractor(),
        null,
        null,
        null,
        new AssertionScriptPreprocessor(),
        new AssertionConditionEvaluator()
    );

    private List<AssertionResult> evaluate(String submission, SQLDDLAssertion... expected) {
        SQLDDLTask task = new SQLDDLTask();
        task.setCheckConstraints(new ArrayList<>());
        task.setAssertions(new ArrayList<>(List.of(expected)));
        EvaluationExecutionResult result = service.executeSubmission(task, SCHEMA + submission, true);
        assertTrue(result.syntaxValid(), () -> "Submission not executable: " + result.errorMessage());
        return result.assertionResults();
    }

    @Test
    void sameName_passes() {
        var results = evaluate("""
            CREATE ASSERTION salary_positive CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary <= 0));
            """, SALARY_POSITIVE);
        assertEquals(List.of(new AssertionResult("salary_positive", true)), results);
    }

    @Test
    void differentName_correctBehaviour_passesWithTaskName() {
        var results = evaluate("""
            CREATE ASSERTION my_check CHECK (NOT EXISTS (SELECT * FROM emp WHERE NOT salary > 0));
            """, SALARY_POSITIVE);
        assertEquals(List.of(new AssertionResult("salary_positive", true)), results);
    }

    @Test
    void sameName_wrongBehaviour_fails() {
        var results = evaluate("""
            CREATE ASSERTION salary_positive CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary < 0));
            """, SALARY_POSITIVE);
        assertEquals(List.of(new AssertionResult("salary_positive", false)), results);
    }

    @Test
    void namesSwapped_bothPass() {
        var results = evaluate("""
            CREATE ASSERTION bonus_limit CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary <= 0));
            CREATE ASSERTION salary_positive CHECK (NOT EXISTS (SELECT * FROM emp WHERE bonus > salary));
            """, SALARY_POSITIVE, BONUS_LIMIT);
        assertEquals(List.of(
            new AssertionResult("salary_positive", true),
            new AssertionResult("bonus_limit", true)
        ), results);
    }

    @Test
    void oneSubmittedAssertion_countsOnlyOnce() {
        // Fulfils both expected assertions, but may only be assigned to one of them.
        var results = evaluate("""
            CREATE ASSERTION combined CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary <= 0 OR bonus > salary));
            """, SALARY_POSITIVE, BONUS_LIMIT);
        assertEquals(1, results.stream().filter(AssertionResult::passed).count());
    }

    @Test
    void assignmentIsOptimal_notGreedy() {
        // "combined" fulfils both, "only_bonus" fulfils only bonus_limit. A greedy assignment would give
        // "combined" to bonus_limit (checked first) and leave salary_positive unfulfilled.
        var results = evaluate("""
            CREATE ASSERTION combined CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary <= 0 OR bonus > salary));
            CREATE ASSERTION only_bonus CHECK (NOT EXISTS (SELECT * FROM emp WHERE bonus > salary));
            """, BONUS_LIMIT, SALARY_POSITIVE);
        assertEquals(List.of(
            new AssertionResult("bonus_limit", true),
            new AssertionResult("salary_positive", true)
        ), results);
    }

    @Test
    void missingAssertion_fails() {
        var results = evaluate("", SALARY_POSITIVE);
        assertEquals(List.of(new AssertionResult("salary_positive", false)), results);
    }

    @Test
    void fixturesOfOneCheckDoNotLeakIntoNextCheck() {
        // Both expected assertions insert id 1 in their successful fixtures and every pair is checked.
        // Without rolling back after each check, the second insert of id 1 violates the primary key.
        SQLDDLAssertion sameIdTwice = new SQLDDLAssertion(
            "id_check",
            "NOT EXISTS (SELECT * FROM emp WHERE id < 0)",
            "INSERT INTO emp VALUES (1, 100, 0);",
            "INSERT INTO emp VALUES (-1, 100, 0);"
        );
        var results = evaluate("""
            CREATE ASSERTION a CHECK (NOT EXISTS (SELECT * FROM emp WHERE salary <= 0));
            CREATE ASSERTION b CHECK (NOT EXISTS (SELECT * FROM emp WHERE id < 0));
            """, SALARY_POSITIVE, sameIdTwice);
        assertEquals(List.of(
            new AssertionResult("salary_positive", true),
            new AssertionResult("id_check", true)
        ), results);
    }
}
