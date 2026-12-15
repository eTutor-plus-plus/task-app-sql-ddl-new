package at.jku.dke.task_app.sql_ddl.evaluation;

import at.jku.dke.etutor.task_app.dto.GradingDto;
import at.jku.dke.etutor.task_app.dto.SubmissionMode;
import at.jku.dke.etutor.task_app.dto.SubmitSubmissionDto;
import at.jku.dke.task_app.sql_ddl.data.entities.SQLDDLAssertion;
import at.jku.dke.task_app.sql_ddl.data.entities.SQLDDLCheckConstraint;
import at.jku.dke.task_app.sql_ddl.data.entities.SQLDDLTask;
import at.jku.dke.task_app.sql_ddl.data.repositories.SQLDDLTaskRepository;
import at.jku.dke.task_app.sql_ddl.dto.SQLDDLSubmissionDto;
import at.jku.dke.task_app.sql_ddl.services.feedback.EvaluationFeedbackService;
import at.jku.dke.task_app.sql_ddl.services.feedback.WhitelistWordService;
import at.jku.dke.task_app.sql_ddl.evaluation.model.assertion.AssertionFeedbackDetail;
import at.jku.dke.task_app.sql_ddl.evaluation.model.assertion.AssertionResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.assertion.ExtractedAssertion;
import at.jku.dke.task_app.sql_ddl.evaluation.model.check.CheckConstraintResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.evaluation.EvaluationExecutionResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.evaluation.EvaluationResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.evaluation.PreprocessingResult;
import at.jku.dke.task_app.sql_ddl.evaluation.model.feedback.*;
import at.jku.dke.task_app.sql_ddl.services.assertion.AssertionConditionEvaluator;
import at.jku.dke.task_app.sql_ddl.services.assertion.AssertionScriptPreprocessor;
import at.jku.dke.task_app.sql_ddl.services.assertion.SqlStatementSplitter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.EntityNotFoundException;
import org.h2.tools.RunScript;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Service that evaluates submissions.
 */
@Service
public class EvaluationService {
    private static final Logger LOG = LoggerFactory.getLogger(EvaluationService.class);
    private static final int OUTPUT_SCALE = 2;

    private final SQLDDLTaskRepository taskRepository;
    private final EvaluationDatabaseConnectionManager connectionManager;
    private final SchemaMetadataExtractor schemaMetadataExtractor;
    private final SchemaComparisonService schemaComparisonService;
    private final WhitelistWordService whitelistWordService;
    private final EvaluationFeedbackService feedbackService;
    private final AssertionScriptPreprocessor assertionScriptPreprocessor;
    private final AssertionConditionEvaluator assertionConditionEvaluator;

    /**
     * Creates a new instance of class {@link EvaluationService}.
     *
     * @param taskRepository          The task repository.
     * @param connectionManager       The database connection manager.
     * @param schemaMetadataExtractor The schema metadata extractor.
     * @param schemaComparisonService The schema comparison service.
     * @param whitelistWordService    Service for whitelist comparisons.
     * @param feedbackService         The feedback service.
     */
    public EvaluationService(
        SQLDDLTaskRepository taskRepository,
        EvaluationDatabaseConnectionManager connectionManager,
        SchemaMetadataExtractor schemaMetadataExtractor,
        SchemaComparisonService schemaComparisonService,
        WhitelistWordService whitelistWordService,
        EvaluationFeedbackService feedbackService,
        AssertionScriptPreprocessor assertionScriptPreprocessor,
        AssertionConditionEvaluator assertionConditionEvaluator
    ) {
        this.taskRepository = taskRepository;
        this.connectionManager = connectionManager;
        this.schemaMetadataExtractor = schemaMetadataExtractor;
        this.schemaComparisonService = schemaComparisonService;
        this.whitelistWordService = whitelistWordService;
        this.feedbackService = feedbackService;
        this.assertionScriptPreprocessor = assertionScriptPreprocessor;
        this.assertionConditionEvaluator = assertionConditionEvaluator;
    }

    /**
     * Evaluates a input.
     *
     * @param submission The input to evaluate.
     * @return The evaluation result.
     */
    @Transactional
    public GradingDto evaluate(SubmitSubmissionDto<SQLDDLSubmissionDto> submission) {
        SQLDDLTask task = this.taskRepository.findById(submission.taskId())
            .orElseThrow(() -> new EntityNotFoundException("Task " + submission.taskId() + " does not exist."));

        LOG.info("Evaluating input for task {} with mode {} and feedback-level {}", submission.taskId(), submission.mode(), submission.feedbackLevel());
        boolean syntaxOnlyRun = submission.mode() == SubmissionMode.RUN;
        EvaluationExecutionResult executionResult = executeSubmission(task, submission.submission().input(), !syntaxOnlyRun);
        EvaluationResult evaluationResult = syntaxOnlyRun
            ? evaluateRun(executionResult, task, submission.submission().input())
            : evaluateWithTask(task, executionResult, submission.submission().input());
        return feedbackService.toGrading(
            task,
            Locale.of(submission.language()),
            evaluationResult,
            submission.feedbackLevel(),
            submission.mode()
        );
    }

    private EvaluationResult evaluateRun(EvaluationExecutionResult executionResult, SQLDDLTask task, String submissionInput) {
        List<String> whitelistViolations = whitelistWordService.findWhitelistViolations(task.getGeneratedWhitelist(), submissionInput);
        List<CriterionEvaluation> criteria = List.of(new CriterionEvaluation(
            "criterium.syntax",
            null,
            executionResult.syntaxValid(),
            new SyntaxFeedbackDetail(executionResult.errorMessage())
        ));

        return new EvaluationResult(
            executionResult.syntaxValid(),
            executionResult.errorMessage(),
            roundPoints(BigDecimal.ZERO),
            false,
            executionResult.syntaxValid() ? "run.syntax.valid" : "run.syntax.invalid",
            whitelistViolations,
            criteria,
            List.of()
        );
    }

    EvaluationResult evaluateWithTask(SQLDDLTask task, EvaluationExecutionResult executionResult, String submissionInput) {
        JsonNode expected = task.getExecutedSolution();
        List<String> whitelistViolations = whitelistWordService.findWhitelistViolations(task.getGeneratedWhitelist(), submissionInput);
        List<CriterionEvaluation> criteria = new ArrayList<>();
        criteria.add(new CriterionEvaluation(
            "criterium.syntax",
            null,
            executionResult.syntaxValid(),
            new SyntaxFeedbackDetail(executionResult.errorMessage())
        ));

        if (!executionResult.syntaxValid()) {
            addBlockedCriterion(criteria, "criterium.tables");
            addBlockedCriterion(criteria, "criterium.primarykey");
            addBlockedCriterion(criteria, "criterium.foreignkey");
            addBlockedCriterion(criteria, "criterium.constraint");
            addBlockedCriterion(criteria, "criterium.assertion");

            return new EvaluationResult(
                false,
                executionResult.errorMessage(),
                roundPoints(BigDecimal.ZERO),
                false,
                "incorrect",
                whitelistViolations,
                criteria,
                List.of(
                    new CriterionCountSummary("criterium.tables", false, 0, 0, null),
                    new CriterionCountSummary("criterium.primarykey", false, 0, 0, null),
                    new CriterionCountSummary("criterium.foreignkey", false, 0, 0, null),
                    new CriterionCountSummary("criterium.constraint", false, 0, 0, null),
                    new CriterionCountSummary("criterium.assertion", false, 0, 0, null)
                )
            );
        }

        JsonNode actual = executionResult.schemaMetadata();
        BigDecimal points = BigDecimal.ZERO;
        List<CriterionCountSummary> criterionCountSummaries = new ArrayList<>();

        boolean tablesMatch = schemaComparisonService.tablesMatch(expected, actual);
        int matchingTables = schemaComparisonService.countMatchingTables(expected, actual);
        int expectedTables = schemaComparisonService.countExpectedTables(expected);
        BigDecimal tablePoints = addComparisonCriterion(
            criteria,
            "criterium.tables",
            tablesMatch,
            task.getTablePoints(),
            matchingTables,
            expectedTables,
            schemaComparisonService.matchingTableNames(expected, actual),
            schemaComparisonService.mismatchingTableNames(expected, actual)
        );
        points = points.add(tablePoints);
        criterionCountSummaries.add(new CriterionCountSummary(
            "criterium.tables",
            tablesMatch,
            matchingTables,
            expectedTables,
            roundPoints(tablePoints)
        ));

        boolean primaryKeyMatch = schemaComparisonService.primaryKeysMatch(expected, actual);
        int matchingPrimaryKeys = schemaComparisonService.countMatchingPrimaryKeys(expected, actual);
        int expectedPrimaryKeys = schemaComparisonService.countExpectedPrimaryKeys(expected);
        BigDecimal primaryKeyPoints = addComparisonCriterion(
            criteria,
            "criterium.primarykey",
            primaryKeyMatch,
            task.getPrimaryKeyPoints(),
            matchingPrimaryKeys,
            expectedPrimaryKeys,
            schemaComparisonService.matchingPrimaryKeyTableNames(expected, actual),
            schemaComparisonService.mismatchingPrimaryKeyTableNames(expected, actual)
        );

        points = points.add(primaryKeyPoints);
        criterionCountSummaries.add(new CriterionCountSummary(
            "criterium.primarykey",
            primaryKeyMatch,
            matchingPrimaryKeys,
            expectedPrimaryKeys,
            roundPoints(primaryKeyPoints)
        ));

        boolean foreignKeyMatch = schemaComparisonService.foreignKeysMatch(expected, actual);
        int matchingForeignKeys = schemaComparisonService.countMatchingForeignKeys(expected, actual);
        int expectedForeignKeys = schemaComparisonService.countExpectedForeignKeys(expected);
        BigDecimal foreignKeyPoints = addComparisonCriterion(
            criteria,
            "criterium.foreignkey",
            foreignKeyMatch,
            task.getForeignKeyPoints(),
            matchingForeignKeys,
            expectedForeignKeys,
            schemaComparisonService.matchingForeignKeyDescriptions(expected, actual),
            schemaComparisonService.mismatchingForeignKeyDescriptions(expected, actual)
        );
        points = points.add(foreignKeyPoints);
        criterionCountSummaries.add(new CriterionCountSummary(
            "criterium.foreignkey",
            foreignKeyMatch,
            matchingForeignKeys,
            expectedForeignKeys,
            roundPoints(foreignKeyPoints)
        ));

        boolean uniqueMatch = schemaComparisonService.uniqueConstraintsMatch(expected, actual);
        int matchingUniqueConstraints = schemaComparisonService.countMatchingUniqueConstraints(expected, actual);
        int expectedUniqueConstraints = schemaComparisonService.countExpectedUniqueConstraints(expected);
        boolean checkConstraintsMatch = executionResult.checkConstraintResults().stream().allMatch(CheckConstraintResult::passed);
        int matchingCheckConstraints = (int) executionResult.checkConstraintResults().stream()
            .filter(CheckConstraintResult::passed)
            .count();
        int expectedCheckConstraints = executionResult.checkConstraintResults().size();
        boolean constraintsMatch = uniqueMatch && checkConstraintsMatch;
        int matchedConstraints = matchingUniqueConstraints + matchingCheckConstraints;
        int expectedConstraints = expectedUniqueConstraints + expectedCheckConstraints;
        BigDecimal constraintPoints = addConstraintCriterion(
            criteria,
            constraintsMatch,
            task.getConstraintPoints(),
            matchedConstraints,
            matchingUniqueConstraints,
            expectedUniqueConstraints,
            executionResult.checkConstraintResults()
        );
        points = points.add(constraintPoints);
        criterionCountSummaries.add(new CriterionCountSummary(
            "criterium.constraint",
            constraintsMatch,
            matchedConstraints,
            expectedConstraints,
            roundPoints(constraintPoints)
        ));

        boolean assertionsMatch = executionResult.assertionResults().stream().allMatch(AssertionResult::passed);
        int matchingAssertions = (int) executionResult.assertionResults().stream()
            .filter(AssertionResult::passed)
            .count();
        int expectedAssertions = task.getAssertions() == null ? 0 : task.getAssertions().size();
        BigDecimal assertionPoints = addAssertionCriterion(
            criteria,
            assertionsMatch,
            matchingAssertions,
            task.getAssertionPoints(),
            executionResult.assertionResults()
        );
        points = points.add(assertionPoints);
        criterionCountSummaries.add(new CriterionCountSummary(
            "criterium.assertion",
            assertionsMatch,
            matchingAssertions,
            expectedAssertions,
            roundPoints(assertionPoints)
        ));

        boolean solved = tablesMatch && primaryKeyMatch && foreignKeyMatch && constraintsMatch && assertionsMatch;
        return new EvaluationResult(
            true,
            null,
            roundPoints(points),
            solved,
            solved ? "correct" : "incorrect",
            whitelistViolations,
            criteria,
            criterionCountSummaries
        );
    }

    private void addBlockedCriterion(List<CriterionEvaluation> criteria, String criterionNameKey) {
        criteria.add(new CriterionEvaluation(
            criterionNameKey,
            roundPoints(BigDecimal.ZERO),
            false,
            new BlockedBySyntaxFeedbackDetail()
        ));
    }

    private BigDecimal addComparisonCriterion(
        List<CriterionEvaluation> criteria,
        String criterionNameKey,
        boolean passed,
        BigDecimal points,
        int matched,
        int totalExpectedEntries,
        List<String> successfulEntries,
        List<String> unsuccessfulEntries
    ) {
        BigDecimal awardedPoints = calculateAwardedPoints(points, matched);
        criteria.add(new CriterionEvaluation(
            criterionNameKey,
            roundPoints(awardedPoints),
            passed,
            new ComparisonFeedbackDetail(successfulEntries, unsuccessfulEntries, totalExpectedEntries)
        ));
        return awardedPoints;
    }

    private BigDecimal addConstraintCriterion(
        List<CriterionEvaluation> criteria,
        boolean passed,
        BigDecimal points,
        int matched,
        int matchingUniqueConstraints,
        int expectedUniqueConstraints,
        List<CheckConstraintResult> checkConstraintResults
    ) {
        BigDecimal awardedPoints = calculateAwardedPoints(points, matched);
        criteria.add(new CriterionEvaluation(
            "criterium.constraint",
            roundPoints(awardedPoints),
            passed,
            new ConstraintFeedbackDetail(
                matchingUniqueConstraints,
                expectedUniqueConstraints,
                checkConstraintResults
            )
        ));
        return awardedPoints;
    }

    private BigDecimal addAssertionCriterion(
        List<CriterionEvaluation> criteria,
        boolean passed,
        int matchedAssertions,
        BigDecimal points,
        List<AssertionResult> assertionResults
    ) {
        BigDecimal awardedPoints = calculateAssertionPoints(points, matchedAssertions);
        criteria.add(new CriterionEvaluation(
            "criterium.assertion",
            roundPoints(awardedPoints),
            passed,
            new AssertionFeedbackDetail(assertionResults)
        ));
        return awardedPoints;
    }

    private BigDecimal calculateAwardedPoints(BigDecimal points, int matched) {
        if (points == null || BigDecimal.ZERO.compareTo(points) == 0) {
            return BigDecimal.ZERO;
        }

        return points.multiply(BigDecimal.valueOf(matched));
    }

    private BigDecimal calculateAssertionPoints(BigDecimal points, int matched) {
        if (points == null || BigDecimal.ZERO.compareTo(points) == 0) {
            return BigDecimal.ZERO;
        }

        return points.multiply(BigDecimal.valueOf(matched));
    }

    private BigDecimal roundPoints(BigDecimal points) {
        return points.setScale(OUTPUT_SCALE, RoundingMode.HALF_UP);
    }

    EvaluationExecutionResult executeSubmission(SQLDDLTask task, String ddl, boolean includeSemanticChecks) {
        PreprocessingResult preprocessingResult = assertionScriptPreprocessor.preprocess(ddl);
        if (!preprocessingResult.errors().isEmpty()) {
            String errorMessage = String.join(" ", preprocessingResult.errors());
            LOG.info("Assertion preprocessing failed for task {}: {}", task.getId(), errorMessage);
            return new EvaluationExecutionResult(false, errorMessage, null, List.of(), List.of());
        }

        try (Connection connection = connectionManager.openForSubmission(task.getId())) {
            RunScript.execute(connection, new StringReader(preprocessingResult.sanitizedDdl()));
            if (!includeSemanticChecks) {
                return new EvaluationExecutionResult(true, null, null, List.of(), List.of());
            }

            JsonNode schemaMetadata = schemaMetadataExtractor.extract(connection, "PUBLIC");
            List<CheckConstraintResult> checkConstraintResults = evaluateCheckConstraints(task.getCheckConstraints(), connection);
            AssertionEvaluationOutcome assertionOutcome = evaluateAssertions(task.getAssertions(), preprocessingResult, connection);
            return new EvaluationExecutionResult(
                true,
                null,
                schemaMetadata,
                checkConstraintResults,
                assertionOutcome.results()
            );
        } catch (SQLException ex) {
            LOG.info("DDL execution failed for task {}: {}", task.getId(), ex.getMessage());
            return new EvaluationExecutionResult(false, ex.getMessage(), null, List.of(), List.of());
        }
    }

    /**
     * Evaluates the expected assertions of the task against the assertions of the submission.
     *
     * <p>Assertions are matched by behaviour, not by name: a submitted assertion fulfils an expected
     * assertion if its {@code CHECK} condition produces the expected outcome for all fixture statements
     * of the expected assertion. Each submitted assertion can fulfil at most one expected assertion; the
     * assignment maximizes the number of fulfilled expected assertions. The feedback always uses the name
     * of the expected assertion from the task.</p>
     *
     * @param expectedAssertions  The assertions defined in the task solution (with fixtures).
     * @param preprocessingResult The preprocessed submission containing the submitted assertions.
     * @param connection          The connection to the database the submission was executed on.
     * @return The assertion results in the order of the expected assertions.
     * @throws SQLException If setting or rolling back a savepoint fails.
     */
    private AssertionEvaluationOutcome evaluateAssertions(
        List<SQLDDLAssertion> expectedAssertions,
        PreprocessingResult preprocessingResult,
        Connection connection
    ) throws SQLException {
        if (expectedAssertions == null || expectedAssertions.isEmpty()) {
            return new AssertionEvaluationOutcome(List.of());
        }

        List<ExtractedAssertion> submissionAssertions = preprocessingResult.assertions();

        // fulfils[i][j]: submitted assertion j behaves like expected assertion i
        boolean[][] fulfils = new boolean[expectedAssertions.size()][submissionAssertions.size()];
        for (int i = 0; i < expectedAssertions.size(); i++) {
            for (int j = 0; j < submissionAssertions.size(); j++) {
                fulfils[i][j] = evaluateAssertion(expectedAssertions.get(i), submissionAssertions.get(j), connection);
            }
        }

        int[] matchedExpectedBySubmission = new int[submissionAssertions.size()];
        Arrays.fill(matchedExpectedBySubmission, -1);
        boolean[] passed = new boolean[expectedAssertions.size()];
        for (int i = 0; i < expectedAssertions.size(); i++) {
            passed[i] = assignSubmissionAssertion(i, fulfils, matchedExpectedBySubmission, new boolean[submissionAssertions.size()]);
        }

        List<AssertionResult> results = new ArrayList<>();
        for (int i = 0; i < expectedAssertions.size(); i++) {
            String name = expectedAssertions.get(i).getName();
            results.add(new AssertionResult(name == null || name.isBlank() ? "<unnamed>" : name, passed[i]));
        }
        return new AssertionEvaluationOutcome(results);
    }

    /**
     * Tries to assign a submitted assertion to the given expected assertion (augmenting path of a maximum
     * bipartite matching). A submitted assertion already assigned to another expected assertion is
     * re-assigned if that other expected assertion can be fulfilled by a different submitted assertion.
     *
     * @param expectedIndex                The index of the expected assertion.
     * @param fulfils                      Which submitted assertions fulfil which expected assertions.
     * @param matchedExpectedBySubmission  For each submitted assertion the index of the assigned expected assertion, or -1.
     * @param visited                      Submitted assertions already visited in the current search.
     * @return {@code true} if an assignment was found.
     */
    private static boolean assignSubmissionAssertion(
        int expectedIndex,
        boolean[][] fulfils,
        int[] matchedExpectedBySubmission,
        boolean[] visited
    ) {
        for (int j = 0; j < matchedExpectedBySubmission.length; j++) {
            if (!fulfils[expectedIndex][j] || visited[j]) {
                continue;
            }
            visited[j] = true;
            if (matchedExpectedBySubmission[j] < 0
                || assignSubmissionAssertion(matchedExpectedBySubmission[j], fulfils, matchedExpectedBySubmission, visited)) {
                matchedExpectedBySubmission[j] = expectedIndex;
                return true;
            }
        }
        return false;
    }

    private List<CheckConstraintResult> evaluateCheckConstraints(List<SQLDDLCheckConstraint> checkConstraints, Connection connection) throws SQLException {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return List.of();
        }

        List<CheckConstraintResult> results = new ArrayList<>();
        for (SQLDDLCheckConstraint checkConstraint : checkConstraints) {
            boolean passed = evaluateCheckConstraint(checkConstraint, connection);
            String name = checkConstraint.getDefinition() == null || checkConstraint.getDefinition().isBlank()
                ? "<unnamed>"
                : checkConstraint.getDefinition();
            results.add(new CheckConstraintResult(name, passed));
        }
        return results;
    }

    private boolean evaluateCheckConstraint(SQLDDLCheckConstraint checkConstraint, Connection connection) throws SQLException {
        var savepoint = connection.setSavepoint();
        try {
            if (!executeSuccessfulStatements(checkConstraint, connection)) {
                return false;
            }
            return executeUnsuccessfulStatements(checkConstraint, connection);
        } finally {
            connection.rollback(savepoint);
        }
    }

    private boolean executeSuccessfulStatements(SQLDDLCheckConstraint checkConstraint, Connection connection) {
        String statements = checkConstraint.getSuccessfulInsertStatements();
        if (statements == null || statements.isBlank()) {
            return true;
        }

        try {
            RunScript.execute(connection, new StringReader(statements));
            return true;
        } catch (SQLException ex) {
            LOG.info("Successful insert statements failed for '{}': {}", checkConstraint.getDefinition(), ex.getMessage());
            return false;
        }
    }

    private boolean executeUnsuccessfulStatements(SQLDDLCheckConstraint checkConstraint, Connection connection) throws SQLException {
        String statements = checkConstraint.getUnsuccessfulInsertStatements();
        if (statements == null || statements.isBlank()) {
            return true;
        }

        for (String statement : SqlStatementSplitter.splitStatements(statements)) {
            if (statement.trim().isBlank()) {
                continue;
            }

            var savepoint = connection.setSavepoint();
            try {
                RunScript.execute(connection, new StringReader(statement));
                LOG.info("Unsuccessful insert statements unexpectedly succeeded for '{}'", checkConstraint.getDefinition());
                return false;
            } catch (SQLException ex) {
                if (!"23513".equals(ex.getSQLState())) {
                    LOG.info(
                        "Unsuccessful insert statements failed for '{}' with unexpected SQL state {}: {}",
                        checkConstraint.getDefinition(),
                        ex.getSQLState(),
                        ex.getMessage()
                    );
                    return false;
                }
            } finally {
                connection.rollback(savepoint);
            }
        }

        return true;
    }

    private boolean evaluateAssertion(
        SQLDDLAssertion expectedAssertion,
        ExtractedAssertion submissionAssertion,
        Connection connection
    ) throws SQLException {
        // Each check runs isolated, so fixture data of one check does not influence the next one.
        var savepoint = connection.setSavepoint();
        try {
            if (!executeAssertionSuccessfulStatements(expectedAssertion, submissionAssertion.definitionSql(), connection)) {
                return false;
            }
            return executeAssertionUnsuccessfulStatements(expectedAssertion, submissionAssertion.definitionSql(), connection);
        } finally {
            connection.rollback(savepoint);
        }
    }

    private boolean executeAssertionSuccessfulStatements(
        SQLDDLAssertion assertion,
        String definitionSql,
        Connection connection
    ) {
        try {
            return assertionConditionEvaluator.matchesExpectedOutcomeForAllStatement(
                connection,
                assertion.getSuccessfulStatements(),
                definitionSql,
                true
            );
        } catch (SQLException ex) {
            LOG.info("Successful assertion statements failed for '{}': {}", assertion.getName(), ex.getMessage());
            return false;
        }
    }

    private boolean executeAssertionUnsuccessfulStatements(
        SQLDDLAssertion assertion,
        String definitionSql,
        Connection connection
    ) {
        try {
            return assertionConditionEvaluator.matchesExpectedOutcomeForEachStatement(
                connection,
                assertion.getUnsuccessfulStatements(),
                definitionSql,
                false
            );
        } catch (SQLException ex) {
            LOG.info("Unsuccessful assertion statements failed for '{}': {}", assertion.getName(), ex.getMessage());
            return false;
        }
    }

    private record AssertionEvaluationOutcome(
        List<AssertionResult> results
    ) {
    }
}
