package com.example.raglab.application;

import java.time.Instant;
import java.util.List;

/** API models for evaluation dataset authoring and interchange. */
public final class EvaluationDatasetDtos {
    private EvaluationDatasetDtos() {}

    public enum ScopeMode { UNRESTRICTED, SPECIFIC, NOT_REQUIRED }
    public enum DatasetStatus { DRAFT, ACTIVE, ARCHIVED }
    public enum Difficulty { EASY, MEDIUM, HARD }
    public enum ExpectedAnswerBehavior { ANSWER, REFUSE, PARTIAL, CLARIFY }
    public enum VersionPolicy { CURRENT, FIXED }
    public enum ImportStrategy { ADD_ONLY, UPSERT_BY_CASE_CODE }

    public record DatasetInput(String name, String description, ScopeMode scopeMode,
            List<String> knowledgeBaseIds, Long expectedRevision) {}
    public record DatasetView(String id, String name, String description, String institutionId,
            long ownerId, ScopeMode scopeMode, DatasetStatus status, long revision,
            List<String> knowledgeBaseIds, long caseCount, long enabledCaseCount, long turnCount,
            Instant createdAt, Instant updatedAt) {}
    public record DatasetStats(long caseCount, long enabledCaseCount, long turnCount,
            long scoredTurnCount, long sourceCount, long unavailableSourceCount) {}
    public record CaseInput(String caseCode, String name, String description, Difficulty difficulty,
            List<String> tags, Boolean enabled, Integer sortOrder, List<TurnInput> turns,
            Long expectedRevision) {}
    public record TurnInput(Integer turnIndex, String question, Boolean evaluationEnabled,
            String referenceAnswer, ExpectedAnswerBehavior expectedAnswerBehavior,
            ChatRoute expectedRoute, List<String> requiredKeywords, List<String> forbiddenKeywords,
            List<ReferenceFact> referenceFacts, String notes, List<ExpectedSourceInput> expectedSources) {}
    public record ReferenceFact(String fact, String expectedValue, String expectedSupport) {}
    public record ExpectedSourceInput(String documentId, String fileName, VersionPolicy versionPolicy,
            String ingestionId, Integer chunkIndex) {}
    public record ExpectedSourceView(String id, String documentId, String fileNameSnapshot,
            VersionPolicy versionPolicy, String ingestionId, Integer chunkIndex,
            boolean available, String unavailableReason) {}
    public record TurnView(String id, int turnIndex, String question, boolean evaluationEnabled,
            String referenceAnswer, ExpectedAnswerBehavior expectedAnswerBehavior, ChatRoute expectedRoute,
            List<String> requiredKeywords, List<String> forbiddenKeywords,
            List<ReferenceFact> referenceFacts, String notes, List<ExpectedSourceView> expectedSources) {}
    public record CaseView(String id, String datasetId, String caseCode, String name, String description,
            Difficulty difficulty, List<String> tags, boolean enabled, int sortOrder, boolean multiTurn,
            ExpectedAnswerBehavior expectedAnswerBehavior, List<TurnView> turns,
            Instant createdAt, Instant updatedAt) {}
    public record CaseSummary(String id, String datasetId, String caseCode, String name,
            Difficulty difficulty, List<String> tags, boolean enabled, int sortOrder,
            boolean multiTurn, int turnCount, ExpectedAnswerBehavior expectedAnswerBehavior,
            String questionPreview, Instant updatedAt) {}
    public record BatchCaseAction(List<String> caseIds, Boolean enabled, Long expectedRevision) {}
    public record ReorderCases(List<String> caseIds, Long expectedRevision) {}
    public record ImportIssue(String location, String field, String reason, String severity) {}
    public record ImportPreview(long datasetRevision, int totalCases, int totalTurns, int expectedNewCount,
            int expectedUpdateCount, int errorCount, int warningCount,
            List<String> unresolvedSources, List<ImportIssue> issues) {}
    public record ImportResult(int createdCount, int updatedCount, long revision) {}
    public record ImportRequest(String strategy, String format) {}
    public record EvaluationExport(int schemaVersion, ExportDataset dataset, List<ExportCase> cases) {}
    public record ExportDataset(String name, String description, ScopeMode scopeMode,
            List<String> knowledgeBaseIds) {}
    public record ExportCase(String caseCode, String name, String description, Difficulty difficulty,
            List<String> tags, boolean enabled, int sortOrder, List<TurnInput> turns) {}
    public record Metadata(List<String> datasetStatuses, List<String> scopeModes,
            List<String> difficulties, List<String> expectedAnswerBehaviors,
            List<String> expectedRoutes, List<String> sourceVersionPolicies,
            List<String> importStrategies, List<String> sortFields) {}
}
