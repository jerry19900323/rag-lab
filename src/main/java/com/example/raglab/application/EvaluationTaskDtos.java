package com.example.raglab.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** API models for asynchronous evaluation tasks and their immutable run results. */
public final class EvaluationTaskDtos {
    private EvaluationTaskDtos() {}

    public enum TaskStatus { CREATED, QUEUED, RUNNING, CANCELLING, CANCELLED, COMPLETED, COMPLETED_WITH_ERRORS, FAILED }
    public enum CaseExecutionStatus { QUEUED, RUNNING, COMPLETED, ERROR, CANCELLED, SKIPPED }
    public enum ExecutionStatus { SUCCESS, ERROR, SKIPPED, CANCELLED }
    public enum ScoreStatus { PASS, FAIL, REVIEW_REQUIRED, ERROR, SKIPPED, NOT_APPLICABLE }
    public enum ScoringMode { RULE_BASED }
    public enum ReviewOutcome { PASS, FAIL }

    public record CreateTask(String taskName, String description, String datasetId,
            List<String> caseIds, String questionMode, EvidenceProcessingMode evidenceProcessingMode,
            Integer concurrency, ScoringMode scoringMode, String evaluationPolicyId) {
        public CreateTask(String taskName,String description,String datasetId,List<String> caseIds,String questionMode,
                EvidenceProcessingMode evidenceProcessingMode,Integer concurrency,ScoringMode scoringMode) {
            this(taskName,description,datasetId,caseIds,questionMode,evidenceProcessingMode,concurrency,scoringMode,null);
        }
    }
    public record RerunTask(String taskName, boolean useLatestDataset, String evaluationPolicyId) {
        public RerunTask(String taskName,boolean useLatestDataset){this(taskName,useLatestDataset,null);}
    }
    public record TaskView(String id, String taskName, String description, String datasetId,
            String datasetNameSnapshot, long datasetRevision, String institutionId, long createdBy,
            TaskStatus status, String questionMode, EvidenceProcessingMode evidenceProcessingMode,
            ScoringMode scoringMode, String evaluationPolicyId, Long evaluationPolicyRevision,
            int concurrency, int totalCases, int totalTurns, int totalScoredTurns,
            int completedCases, int completedTurns, int passedCount, int failedCount, int reviewRequiredCount,
            int errorCount, int cancelledCount, int skippedCount, Instant startedAt, Instant finishedAt,
            Instant createdAt, Instant updatedAt, String failureReason) {
        public TaskView(String id,String taskName,String description,String datasetId,String datasetNameSnapshot,
                long datasetRevision,String institutionId,long createdBy,TaskStatus status,String questionMode,
                EvidenceProcessingMode evidenceProcessingMode,ScoringMode scoringMode,int concurrency,
                int totalCases,int totalTurns,int totalScoredTurns,int completedCases,int completedTurns,
                int passedCount,int failedCount,int reviewRequiredCount,int errorCount,int cancelledCount,
                int skippedCount,Instant startedAt,Instant finishedAt,Instant createdAt,Instant updatedAt,
                String failureReason) {
            this(id,taskName,description,datasetId,datasetNameSnapshot,datasetRevision,institutionId,createdBy,
                    status,questionMode,evidenceProcessingMode,scoringMode,null,null,concurrency,totalCases,
                    totalTurns,totalScoredTurns,completedCases,completedTurns,passedCount,failedCount,
                    reviewRequiredCount,errorCount,cancelledCount,skippedCount,startedAt,finishedAt,createdAt,
                    updatedAt,failureReason);
        }
    }
    public record TaskMetadata(List<String> statuses, List<String> questionModes,
            List<String> evidenceProcessingModes, List<String> scoringModes,
            int defaultConcurrency, int maxConcurrency, int maxConcurrentCases, int maxCases) {}
    public record TaskProgress(String taskId, TaskStatus status, int totalCases, int totalTurns,
            int completedCases, int completedTurns, int passedCount, int failedCount,
            int reviewRequiredCount, int errorCount, int skippedCount, int cancelledCount,
            Instant updatedAt) {}
    public record TaskSnapshot(String schemaVersion, String datasetScopeMode, List<String> knowledgeBaseIds,
            String questionMode, String evidenceProcessingMode, String scoringMode,
            String evaluatorVersion, List<CaseSnapshot> cases, Map<String, Object> runtimeSnapshot) {
        public TaskSnapshot(String schemaVersion,String datasetScopeMode,List<String> knowledgeBaseIds,
                String questionMode,String evidenceProcessingMode,String scoringMode,String evaluatorVersion,
                List<CaseSnapshot> cases) {
            this(schemaVersion,datasetScopeMode,knowledgeBaseIds,questionMode,evidenceProcessingMode,
                    scoringMode,evaluatorVersion,cases,Map.of());
        }
        public TaskSnapshot { knowledgeBaseIds=knowledgeBaseIds==null?List.of():List.copyOf(knowledgeBaseIds);
            cases=cases==null?List.of():List.copyOf(cases);runtimeSnapshot=runtimeSnapshot==null?Map.of():Map.copyOf(runtimeSnapshot); }
    }
    public record CaseSnapshot(String originalCaseId, String caseCode, String name, String difficulty,
            List<String> tags, int sortOrder, List<TurnSnapshot> turns) {}
    public record TurnSnapshot(String originalTurnId, int turnIndex, String question,
            boolean evaluationEnabled, String referenceAnswer, String expectedAnswerBehavior,
            String expectedRoute, List<String> requiredKeywords, List<String> forbiddenKeywords,
            List<EvaluationDatasetDtos.ReferenceFact> referenceFacts, String notes,
            List<EvaluationDatasetDtos.ExpectedSourceView> expectedSources) {}
    public record RuleResult(String ruleCode, Object expectedValue, Object actualValue,
            ScoreStatus result, String reason, boolean scored) {}
    public record SourceMatch(String documentId, String ingestionId, Integer chunkIndex,
            String stage, boolean matched, String reason, Integer rank) {}
    public record TurnResultView(String turnResultId, String caseCode, String caseName,
            int turnIndex, ExecutionStatus executionStatus, ScoreStatus scoringStatus,
            String actualAnswer, String actualRoute, String actualAnswerBehavior, String evidenceStatus,
            List<Map<String, Object>> actualRetrievedSources, List<Map<String, Object>> actualContextSources,
            List<Map<String, Object>> actualCitedSources, List<RuleResult> scoringDetails, Double ruleScore,
            Long durationMs, Long firstTokenMs, Long promptTokens, Long completionTokens, Long totalTokens,
            Integer observedModelCallCount,
            String errorCode, String errorMessage, Instant startedAt, Instant finishedAt,
            ReviewRecord review, Map<String, Object> traceSummary, TurnSnapshot expectedTurn) {}
    public record ReviewRecord(String outcome, String notes, long reviewerId, Instant createdAt) {}
    public record SubmitReview(ReviewOutcome outcome, String notes) {}
    public record TaskReport(String taskId, TaskStatus status, int totalCases, int totalTurns,
            int totalScoredTurns, long executedTurns, Long observedModelCalls, Map<String, Metric> metrics,
            Map<String, Long> statusCounts, Map<String, Long> failureReasons,
            Long totalDurationMs, Instant generatedAt) {}
    public record Metric(Double value, double numerator, double denominator, String status) {}
}
