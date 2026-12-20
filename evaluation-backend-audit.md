# Evaluation Backend Architecture and API Audit

Audit date: 2026-12-20  
Scope: current workspace source, Flyway scripts, tests and `docs/decisions/api-reference.md`. No business source, configuration, database or existing API document was changed for this audit. The current runtime could not be queried (see §8).

## 1. Evidence and status convention

Statuses below describe source-backed implementation, not deployment readiness:

- `IMPLEMENTED`: executable code path exists in current source.
- `PARTIAL`: a working path exists, but requested breadth or semantics are incomplete.
- `API_ONLY`: mapping/DTO exists without substantive business execution.
- `RESERVED`: descriptor/config/template only; not executable.
- `MISSING`: no matching implementation found.
- `BLOCKED`: a concrete environment or implementation blocker prevents validation.

Runtime status is separate: `VERIFIED`, `NOT_VERIFIED`, `FAILED`, `NOT_APPLICABLE`.
“Implemented” does not mean the current deployment has that code or that external dependencies are healthy.

## 2. M01–M18 capability matrix

| ID | Module and source evidence | Status | Runtime |
|---|---|---|---|
| M01 | Dataset CRUD/list/detail, status transitions, copy, stats, KB scope, import/export/template and source candidates: `EvaluationDatasetController`, `EvaluationDatasetService`, `EvaluationDatasetDtos`, V15. Revision is used for delete/status/import and dataset update carries `expectedRevision`. | IMPLEMENTED | NOT_VERIFIED |
| M02 | Cases and turns are nested under datasets. Atomic case save, list filters, full detail, copy, batch enable/disable/delete, reorder, tags and expected sources are implemented. Fields in `CaseInput`/`TurnInput` include difficulty/tags/enabled/order; ordered turns, answer/behavior/route, keywords, reference facts, notes and expected sources/version/chunk. | IMPLEMENTED | NOT_VERIFIED |
| M03 | Task snapshot, async executor, status/progress, start/cancel/rerun/delete, per-case session isolation and results are in `EvaluationTaskService`; task execution calls the existing `ChatService` execution path. Snapshot captures dataset/case/turn data and a runtime snapshot. | IMPLEMENTED | NOT_VERIFIED |
| M04 | `EvaluationEngine` registers `RULE_BASED`, `RETRIEVAL_METRICS`, `EMBEDDING_SIMILARITY`, `LLM_JUDGE`; duplicate evaluator codes fail startup. Policy CRUD, templates, capability/availability validation and `EvaluationPolicyAggregator` exist. Templates do not make unavailable dimensions executable. | IMPLEMENTED | NOT_VERIFIED |
| M05 | `EvaluationSemanticEvaluator` resolves `EMBEDDING` only, obtains vectors through `EmbeddingService`, computes cosine and persists raw and normalized observations. Missing input/model, long input, bad/zero/dimension-mismatched vectors and external-data authorization are represented as N/A/error. | IMPLEMENTED | NOT_VERIFIED |
| M06 | `EvaluationLlmJudgeEvaluator` resolves `EVALUATION_JUDGE`, builds one request for configured dimensions, validates JSON/schema/dimensions/references and records per-dimension diagnostics. No fallback to answer/judge-generation purposes. Errors do not turn the RAG answer execution into an answer failure. | IMPLEMENTED | NOT_VERIFIED |
| M07 | Task/case/turn result and score detail endpoints exist. `TurnResultView` contains execution/scoring state, answer/route/behavior, evidence state, retrieved/context/cited sources, rule detail, timing/tokens/model-call count/error/trace summary and expected turn snapshot. | IMPLEMENTED | NOT_VERIFIED |
| M08 | Review is append-only: `POST .../reviews`, `GET .../reviews`, `ReviewOutcome=PASS|FAIL`, reviewer ID/time/notes. It records a human opinion separately; source does not replace the original automated result. There is no dedicated global review-queue endpoint. | PARTIAL | NOT_VERIFIED |
| M09 | Advanced report, dimensions, groups, failures, performance, tokens, retrieval, behavior and JSON/XLSX task export are implemented by `EvaluationAnalyticsService`. Metrics derive from persisted results/trace summary. Missing measurements are unavailable/null where implemented; cost is not generally calculable without configured prices. | IMPLEMENTED | NOT_VERIFIED |
| M10 | Strict/intersection comparability, create/list/detail, paged differences, config differences, gate outcomes and JSON/XLSX export/delete exist. The comparison is persisted as a frozen analysis over task results. Source-level details and population limits are described in service/API docs; no model call is made. | IMPLEMENTED | NOT_VERIFIED |
| M11 | Unified draft CRUD, review, batch submit/review/publish, source provenance and duplicate check exist in `EvaluationCaseDraftService`; V19. `shareOriginContent` is read into draft detail and update accepts nullable query value (absent preserves stored value; explicit true/false is distinct). Source and access permission are separately checked. Batch APIs exist, but atomicity is per service transaction path and should be verified against real DB. | IMPLEMENTED | NOT_VERIFIED |
| M12 | Eligibility, preview, single/multi-turn history draft creation use stable conversation/request/message identifiers and owner access; original question and original answer are separated from editable reference answer. Current history/Trace expiration and source availability are diagnosed. | IMPLEMENTED | NOT_VERIFIED |
| M13 | `POST /evaluation-case-drafts/evaluation-results` converts an authorized persisted turn result to an `EVALUATION_RESULT` draft, carries task/result provenance and supports context turn IDs. Existing result is not edited. Supported statuses and repeated conversion are checked in service. | IMPLEMENTED | NOT_VERIFIED |
| M14 | Generation capabilities, validate/scope preview, create/list/detail/progress/results/drafts/start/cancel/retry/copy are implemented in `EvaluationGenerationController/Service`. Uses independent `EVALUATION_GENERATION`; source snapshot and model/prompt/config snapshot; output goes through AI_GENERATED drafts, not direct cases. | IMPLEMENTED | NOT_VERIFIED |
| M15 | Exact/idempotent duplicate checks exist; optional bounded Embedding semantic duplicate risk detection is implemented, risk only. Seeded stratified sampling affects chosen chunks and persists actual seed/algorithm/source snapshot. Missing/invalid candidates, quotas and draft/source diagnostics are present. “No-answer” probe is bounded and cannot prove absence from the entire corpus; human verification remains required. | PARTIAL | NOT_VERIFIED |
| M16 | Actual enum includes `ANSWER`, `CHAT`, `ROUTING`, `QUERY_REWRITE`, `DOCUMENT_SUMMARY`, `INFORMATION_EXTRACTION`, `TRANSLATION`, `EVIDENCE_REVIEW`, `EVALUATION_JUDGE`, `EVALUATION_GENERATION`, `EMBEDDING`, plus multimodal/vision/OCR/speech/image/video/rerank purposes. Admin management endpoints exist. Judge/generation supported only by configured chat-compatible providers; no silent fallback. | IMPLEMENTED | NOT_VERIFIED |
| M17 | Bearer auth resolves active internal accounts; services enforce owner/institution, dataset, KB and document ACL checks. Evaluation external-data flag defaults false; semantic/judge calls need permission. Draft origin content has explicit sharing and creator/ACL checks. Logs avoid secrets by design in sampled paths. Cross-service runtime enforcement and real external-provider authorization remain unverified. | PARTIAL | NOT_VERIFIED |
| M18 | Auth `/me`, login/logout/password, admin user/department, model usage/provider/assignment, KB and document APIs are present. No separate frontend navigation/feature-permission catalogue or role-permission matrix endpoint was found; admin gating uses `AuthUser.isAdmin()`. | PARTIAL | NOT_VERIFIED |

### 2.1 Other related capabilities

`M19 Search test/diagnostics`: `/api/search/test` and `/api/search` expose test/search paths. `SearchTestServiceTest` currently has the three named failures in §7. This audit did not modify the retrieval implementation.  
`M20 Document ingestion`: documents can be previewed, synchronously/asynchronously indexed, queried, moved between KBs and deleted; generation depends on current completed ingestion and authorization. Document ingestion is not an evaluation function itself.

## 3. Complete evaluation HTTP interface inventory

The six evaluation-specific controllers below contain **106 real mappings** in source: Dataset 25, Task 17, Policy 16, Analytics 17, Draft 18, Generation 13. The paths already include `/api`; `application.yml` sets `server.port=${SERVER_PORT:8080}` and no servlet context path was found. Authentication is enforced by `BearerAuthenticationFilter` for `/api/**` except health, captcha and login. All routes below require a valid bearer session unless explicitly noted. Services apply additional resource/owner/institution/ACL checks. Mapping source is the listed controller; the service/DTO source is included for each family.

### M01/M02 — `/api/evaluation-datasets` (`EvaluationDatasetController`)

Controller methods in mapping order: `metadata`, `create`, `list`, `get`, `update`, `delete`, `activate`, `archive`, `restore`, `copy`, `stats`, `cases`, `createCase`, `getCase`, `updateCase`, `deleteCase`, `copyCase`, `batchCases`, `reorder`, `tags`, `export`, `template`, `validateImport`, `importFile`, `sourceCandidates`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationDatasetController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/metadata` | none | `Metadata` | Auth filter applies; no per-dataset resource. |
| POST `/` | body `DatasetInput(name,description,scopeMode,knowledgeBaseIds,expectedRevision)` | `DatasetView` | Create; scope `UNRESTRICTED|SPECIFIC|NOT_REQUIRED`; status starts DRAFT. |
| GET `/` | `page=0,size=20,query,status,knowledgeBaseId,createdBy,sort=updatedAt` | `PagedResult<DatasetView>` | Dataset ACL; `DatasetStatus=DRAFT|ACTIVE|ARCHIVED`. |
| GET `/{datasetId}` | path datasetId | `DatasetView` | Dataset read permission. |
| PUT `/{datasetId}` | path; `DatasetInput` | `DatasetView` | Revision in input. |
| DELETE `/{datasetId}?expectedRevision=` | path + query | empty | Revision required; referenced resources constrain deletion. |
| POST `/{datasetId}/activate` | `RevisionRequest(expectedRevision)` | `DatasetView` | Validates executable cases. |
| POST `/{datasetId}/archive` | `RevisionRequest` | `DatasetView` | Revision/status rules. |
| POST `/{datasetId}/restore` | `RevisionRequest` | `DatasetView` | Restores to DRAFT. |
| POST `/{datasetId}/copy` | `CopyDatasetRequest(name)` | `DatasetView` | Deep copy with fresh IDs. |
| GET `/{datasetId}/stats` | path | `DatasetStats` | case/enabled/turn/scored/source availability. |
| GET `/{datasetId}/cases` | `page,size,caseCode,query,difficulty,tag,enabled,multiTurn,behavior,sort=sortOrder` | `PagedResult<CaseSummary>` | Case filters. |
| POST `/{datasetId}/cases` | `CaseInput` | `CaseView` | Atomic case + ordered turns + sources. |
| GET `/{datasetId}/cases/{caseId}` | path | `CaseView` | Full turns/facts/sources. |
| PUT `/{datasetId}/cases/{caseId}` | `CaseInput` | `CaseView` | Replaces nested case content; carries revision. |
| DELETE `/{datasetId}/cases/{caseId}?expectedRevision=` | path + query | empty | Revision required. |
| POST `/{datasetId}/cases/{caseId}/copy` | `CopyCaseRequest(caseCode,name,expectedRevision)` | `CaseView` | Dataset scoped. |
| POST `/{datasetId}/cases/batch?action=ENABLE\|DISABLE\|DELETE` | `BatchCaseAction(caseIds,enabled,expectedRevision)` | empty | All IDs checked. |
| POST `/{datasetId}/cases/reorder` | `ReorderCases(caseIds,expectedRevision)` | empty | IDs must belong to dataset. |
| GET `/{datasetId}/tags` | path | `List<String>` | Dataset scoped. |
| GET `/{datasetId}/export?format=json\|xlsx` | path/query | JSON or XLSX bytes | Auth and dataset read. |
| GET `/template?format=xlsx` | query | XLSX bytes | Auth filter; no dataset. |
| POST `/{datasetId}/imports/validate` | multipart `file`, `strategy=ADD_ONLY|UPSERT_BY_CASE_CODE` | `ImportPreview` | No write. |
| POST `/{datasetId}/imports` | multipart `file`, `strategy`, query `expectedRevision` | `ImportResult` | Revalidates then writes. |
| GET `/{datasetId}/available-sources` | `page,size,query` | `PagedResult<DocumentSummary>` | Readable documents within dataset KB scope. |

DTO definitions are in `EvaluationDatasetDtos.java`. `CaseInput` includes case code/name/description/difficulty/tags/enabled/sortOrder/turns/expectedRevision. Each `TurnInput` includes turn index/question/evaluationEnabled/referenceAnswer/expectedAnswerBehavior/expectedRoute/requiredKeywords/forbiddenKeywords/referenceFacts/notes/expectedSources. Source version is `CURRENT|FIXED`; fixed may bind ingestion and optional chunk. `ReferenceFact(fact,expectedValue,expectedSupport)`. `ChatRoute` is reused.

### M03/M07/M08 — `/api/evaluation-tasks` (`EvaluationTaskController`)

Controller methods in mapping order: `metadata`, `create`, `list`, `get`, `snapshot`, `progress`, `report`, `start`, `cancel`, `rerun`, `delete`, `results`, `caseDetail`, `turnDetail`, `dimensions`, `review`, `reviews`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationTaskController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/metadata` | none | `TaskMetadata` | status/modes/limits. |
| POST `/` | `CreateTask(taskName,description,datasetId,caseIds,questionMode,evidenceProcessingMode,concurrency,scoringMode,evaluationPolicyId?)` | `TaskView` (201) | Active dataset, enabled cases, permissions and policy preflight. |
| GET `/` | `page,size,query,status` | `PagedResult<TaskView>` | Owner/institution/admin scope. |
| GET `/{taskId}` | path | `TaskView` | Access checked. |
| GET `/{taskId}/snapshot` | path | `TaskSnapshot` | Immutable run/data and runtime snapshot. |
| GET `/{taskId}/progress` | path | `TaskProgress` | Poll. |
| GET `/{taskId}/report` | path | `TaskReport` | Base report. |
| POST `/{taskId}/start` | path | `TaskView` | Idempotent start. |
| POST `/{taskId}/cancel` | path | `TaskView` | Queued/running cancellation. |
| POST `/{taskId}/rerun` | optional `RerunTask(taskName,useLatestDataset,evaluationPolicyId?)` | `TaskView` (201) | New task; snapshots not overwritten. |
| DELETE `/{taskId}` | path | empty (204) | Non-active task. |
| GET `/{taskId}/results` | `page,size,caseCode,scoringStatus,executionStatus` | `PagedResult<TurnResultView>` | Turn-result page. |
| GET `/{taskId}/cases/{caseResultId}` | path | `List<TurnResultView>` | Ordered turns for case run. |
| GET `/{taskId}/results/{turnResultId}` | path | `TurnResultView` | Full turn result. |
| GET `/{taskId}/results/{turnResultId}/dimensions` | path | aggregation map/list | Reads `evaluationAggregation` in trace summary, fallback N/A. |
| POST `/{taskId}/results/{turnResultId}/reviews` | `SubmitReview(outcome=PASS|FAIL,notes)` | `ReviewRecord` | Append-only human review. |
| GET `/{taskId}/results/{turnResultId}/reviews` | path | `List<ReviewRecord>` | History. |

`EvaluationTaskDtos`: task states `CREATED,QUEUED,RUNNING,CANCELLING,CANCELLED,COMPLETED,COMPLETED_WITH_ERRORS,FAILED`; execution `SUCCESS,ERROR,SKIPPED,CANCELLED`; scoring `PASS,FAIL,REVIEW_REQUIRED,ERROR,SKIPPED,NOT_APPLICABLE`; current `ScoringMode` enum only `RULE_BASED` (policy-backed scoring is separately represented by policy ID/snapshot). Results contain retrieved/context/cited sources, scores, timings, nullable token fields, observed calls, errors and trace summary.

### M04/M05/M06 — `/api/evaluation-policies` (`EvaluationPolicyController`)

Controller methods in mapping order: `list`, `get`, `create`, `update`, `delete`, `copy`, `status`, `validate`, `tasks`, `templates`, `fromTemplate`, `evaluators`, `dimensions`, `modelCapabilities`, `compatibility`, `taskSnapshot`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationPolicyController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/` | `page,size,query,status` | `PagedResult<PolicyView>` | Institution scoped. |
| GET `/{id}` | path | `PolicyView` | Includes dimensions/revision. |
| POST `/` | `PolicyInput` | `PolicyView` (201) | DRAFT. |
| PUT `/{id}` | `PolicyInput(expectedRevision,...)` | `PolicyView` | Optimistic revision. |
| DELETE `/{id}` | path | empty (204) | Blocked if tasks refer to policy. |
| POST `/{id}/copy` | `CopyPolicy(name)` | `PolicyView` (201) | New draft. |
| POST `/{id}/status` | `PolicyStatus(status,expectedRevision)` | `PolicyView` | DRAFT/ACTIVE/ARCHIVED transitions. |
| POST `/{id}/validate` | path | `Validation` | Capability/input/model checks. |
| GET `/{id}/tasks` | path | list of maps | Bound tasks/snapshot revision. |
| GET `/templates` | none | `List<Template>` | Read-only built-ins. |
| POST `/from-template` | `TemplateRequest(templateCode,name)` | `PolicyView` (201) | Creates draft. |
| GET `/capabilities/evaluators` | none | `List<EvaluatorDescriptor>` | Registry. |
| GET `/capabilities/dimensions` | none | `List<DimensionDescriptor>` | Live availability. |
| GET `/capabilities/models` | none | map by evaluation judge/generation purpose | No model call. |
| GET `/compatibility?policyId=&datasetId=` | query | `Validation` | Current dataset ACL/status + policy. |
| GET `/task-snapshot/{taskId}` | path | map | Task permission checked. |

`PolicyInput`: code/name/description/overallPassThreshold/aggregationMode/missingMetricPolicy/reviewPolicy/dimensions/expectedRevision. Each dimension: dimensionCode/evaluatorCode/enabled/required/weight/passThreshold/hardGate/sortOrder/configuration. Aggregation modes `RULE_ONLY|WEIGHTED|HARD_GATE_AND_WEIGHTED`; missing metrics `REQUIRE_ALL|IGNORE_OPTIONAL`; review policy `REVIEW_REQUIRED|AUTO_FAIL`. Hard gate must be required and have a threshold. `EvaluationEngine` runtime evaluators actually registered: RULE_BASED, RETRIEVAL_METRICS, EMBEDDING_SIMILARITY, LLM_JUDGE. Dimension catalog is broader; descriptor `implemented/availability/unavailableReason` must be consulted. Not every catalog dimension is a distinct independently executable scorer.

### M09/M10 — `/api/evaluation-analytics` (`EvaluationAnalyticsController`)

Controller methods in mapping order: `report`, `dimensions`, `groups`, `failures`, `performance`, `tokens`, `retrieval`, `behavior`, `exportTask`, `comparability`, `create`, `list`, `get`, `differences`, `config`, `exportComparison`, `delete`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationAnalyticsController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/tasks/{taskId}/report` | path | map | Advanced report. |
| GET `/tasks/{taskId}/dimensions` | path | map | Persisted dimension aggregates. |
| GET `/tasks/{taskId}/groups` | path | map | Difficulty/tag/route/behavior/turn grouping where available. |
| GET `/tasks/{taskId}/failures` | path | map | Observed attributions, not inferred causal truth. |
| GET `/tasks/{taskId}/performance` | path | map | Request/stage metrics recorded. |
| GET `/tasks/{taskId}/tokens` | path | map | Per-model usage and base metrics. |
| GET `/tasks/{taskId}/retrieval` | path | map | Retrieval/context/citation measures. |
| GET `/tasks/{taskId}/behavior` | path | map | Confusion data. |
| GET `/tasks/{taskId}/export?format=json\|xlsx` | path/query | bytes | Persisted report export. |
| GET `/comparability?baselineTaskId=&controlTaskIds=&mode=STRICT` | query | map | Preview only. |
| POST `/comparisons` | `CreateComparison(name,baselineTaskId,controlTaskIds,mode,qualityGates)` | map | Frozen comparison. |
| GET `/comparisons` | `page,size` | map | Paged wrapper. |
| GET `/comparisons/{comparisonId}` | path | map | Snapshot/gates. |
| GET `/comparisons/{comparisonId}/differences` | `caseCode,status,page,size` | map | Paged differences. |
| GET `/comparisons/{comparisonId}/configuration` | path | map | Sanitized differences. |
| GET `/comparisons/{comparisonId}/export?format=json\|xlsx` | path/query | bytes | Export. |
| DELETE `/comparisons/{comparisonId}` | path | empty | Comparison record only. |

Analytics metrics are calculated from saved task/turn/source/dimension data; reports do not invoke RAG or judge models. Some timing/model/token fields are only available when captured in the source run; missing values are not reliable zeros. Costs are not verified unless a trusted price configuration exists. Comparison matching/quality conclusions are constrained by mode and snapshots; no claim of statistical significance is implied by mere aggregate change.

### M11/M12/M13 — `/api/evaluation-case-drafts` (`EvaluationCaseDraftController`)

Controller methods in mapping order: `eligibility`, `preview`, `duplicateCheck`, `fromHistory`, `createAuthored`, `fromEvaluationResult`, `list`, `get`, `update`, `delete`, `submit`, `batchSubmit`, `review`, `batchReview`, `publish`, `batchPublish`, `reviews`, `source`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationCaseDraftController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/history/{conversationId}/eligibility` | path | map | Caller’s history eligibility. |
| POST `/history/preview` | `HistoryRequest(datasetId,conversationId,requestIds,scoredRequestIds,includeOriginalContent)` | map | Preview only. |
| POST `/duplicates/check` | `DuplicateCheckRequest(datasetId,questions,originType,sourceReference)` | map | Exact/source duplicate. |
| POST `/history` | `CreateHistoryDraft(history,caseInput,useOriginalAnswersAsReference)` | map | History provenance. |
| POST `/` | `AuthoredDraftRequest(datasetId,originType,caseInput,sourceReference)` | map | MANUAL/IMPORT/future AI source. |
| POST `/evaluation-results` | `EvaluationResultRequest(datasetId,taskId,turnResultId,caseCode,name,includeSuccessful,shareOriginContent,contextTurnResultIds)` | map | Regression draft. |
| GET `/` | `datasetId,page,size,status,originType` | `PagedResult<Map>` | Dataset scope. |
| GET `/{draftId}` | path | map | Detail includes current `shareOriginContent`; original content may be redacted. |
| PUT `/{draftId}?expectedRevision=&shareOriginContent=` | body `CaseInput` | map | Nullable query field: absent preserves current state; explicit bool requests change. |
| DELETE `/{draftId}?expectedRevision=` | path/query | empty | Owner/revision/status guarded. |
| POST `/{draftId}/submit?expectedRevision=` | query | map | DRAFT/REJECTED transition. |
| POST `/batch/submit` | `List<DraftRevision>` | list of maps | Bounded by settings. |
| POST `/{draftId}/review?expectedRevision=` | `ReviewInput(decision,note)` | map | `APPROVE|REJECT|RETURN`. |
| POST `/batch/review` | `BatchReviewRequest(items)` | list | Bounded batch. |
| POST `/{draftId}/publish` | `PublishRequest(expectedDraftRevision,expectedDatasetRevision,confirmSharedPublication)` | map | Approved draft; existing case save. |
| POST `/batch/publish` | `BatchPublishRequest(items,confirmSharedPublication)` | list | Service batch path. |
| GET `/{draftId}/reviews` | path | list | Audit history. |
| GET `/published-cases/{caseId}/source` | path | map | Permission-filtered provenance. |

Statuses observed in service/migration: `DRAFT`, `PENDING_REVIEW`, `APPROVED`, `REJECTED`, `PUBLISHED`; origin types include `MANUAL`, `IMPORT`, `CHAT_HISTORY`, `EVALUATION_RESULT`, `AI_GENERATED`. `shareOriginContent` is not itself an ACL grant: source reads still require original-access and target-dataset authorization. No draft API is allowed to reveal original conversation/document content solely because the boolean is true.

### M14/M15 — `/api/evaluation-generation` (`EvaluationGenerationController`)

Controller methods in mapping order: `capabilities`, `validate`, `scopePreview`, `create`, `list`, `get`, `progress`, `results`, `drafts`, `start`, `cancel`, `retry`, `copy`. Exact signatures and source positions are in `src/main/java/com/example/raglab/api/EvaluationGenerationController.java`.

| Method + exact path | Input/path/query | Response | Notes |
|---|---|---|---|
| GET `/capabilities` | none | map | model/detection status, enums, limits. |
| POST `/validate` | `CreateRequest` | map | Permission, range, model and config preview. |
| POST `/scope-preview` | `CreateRequest` | map | Validation alias, no write/model call. |
| POST `/tasks` | `CreateRequest` | map | Creates task snapshot. |
| GET `/tasks` | `page,size,status` | `PagedResult<Map>` | Owner/institution scoped. |
| GET `/tasks/{taskId}` | path | map | Detail/batch diagnostics. |
| GET `/tasks/{taskId}/progress` | path | map | Poll counters/status. |
| GET `/tasks/{taskId}/results` | `page,size` | `PagedResult<Map>` | Batch outcomes. |
| GET `/tasks/{taskId}/drafts` | `page,size` | `PagedResult<Map>` | AI_GENERATED drafts. |
| POST `/tasks/{taskId}/start?retryFailed=false` | query | map | Start/retry selected failed batches. |
| POST `/tasks/{taskId}/cancel` | path | map | Cancellation. |
| POST `/tasks/{taskId}/retry-failed` | path | map | Failed batches only. |
| POST `/tasks/{taskId}/copy` | `CopyRequest(name,idempotencyKey,seed,regenerateSeed)` | map | Copies config. |

`CreateRequest` includes taskName/description/datasetId/knowledgeBaseIds/documentIds/targetCases/language/questionTypes/difficultyDistribution/multiTurnRatio/maxTurns/allowCrossDocument/includeNoAnswer/includePartial/idempotencyKey/seed/per-task call/output/token budgets/chunkRanges/semanticDuplicateCheck. Task states in docs/source include CREATED/QUEUED/RUNNING/COMPLETED/PARTIAL/FAILED and cancellation states. Outputs are disabled AI_GENERATED drafts and must go through M11 review/publish. Seed sampling algorithm currently reports `SEEDED_STRATIFIED_CHUNK_SAMPLE_V1`; explicit selection has a separate algorithm code. Similarity results are warnings, never automatic deletion. No-answer sampling/probe does not prove corpus-wide absence.

## 4. Supporting APIs and M18 navigation dependencies

These are not counted in the 106 evaluation-specific mappings, but the UI/workflows depend on them. All paths are source mappings (no extra context path observed).

| Controller | Actual endpoints | Access/data notes |
|---|---|---|
| `AuthController` `/api/auth` | GET `/captcha`; POST `/login`; GET `/me`; POST `/logout`; POST `/password/change` | Captcha/login public in bearer filter; rest require bearer. No navigation permission catalogue. |
| `ModelSettingsController` `/api/admin` | GET `/model-providers`; GET `/model-usage-types`; GET/POST `/model-connections`; PUT/DELETE `/model-connections/{id}`; GET `/model-connections/{id}/models`; POST `/model-connections/{id}/test`; GET `/model-assignments`; PUT `/model-assignments/{purpose}` | Admin only. `ModelPurpose` is as in M16. Provider support is separately checked. |
| `KnowledgeBaseController` `/api/knowledge-bases` | GET `/`; GET `/{knowledgeBaseId}`; POST `/`; PUT/DELETE `/{knowledgeBaseId}`; PUT `/{knowledgeBaseId}/authorization` | Readable KBs filtered by ACL; admin for management/authorization. |
| Document controllers `/api/documents` | GET `/`; GET `/{documentId}`; GET `/replacement-targets`; GET `/{documentId}/ingestions`; POST `/preview`; POST `/index`; POST `/index/async`; GET `/index-jobs/{jobId}`; POST `/{documentId}/index/async`; POST `/{documentId}/summary/rebuild`; DELETE `/{documentId}`; PUT `/{documentId}/knowledge-base` | Reuse document read/maintain ACL. Exact multipart/query DTOs live in controllers. |
| `ChatController` `/api/chat` | POST `/conversations`; GET `/conversations`; GET `/conversations/page`; GET `/{conversationId}/messages`; GET `/{conversationId}/messages/page`; GET `/{conversationId}/traces`; DELETE `/{conversationId}`; POST `/ask`; POST `/ask/stream` | Own-conversation permission. History-draft conversion uses this persisted history/Trace. |
| `DepartmentController` `/api/departments` | GET `/`; POST `/`; PUT/DELETE `/{departmentId}` | Admin mutation; list is bearer-filtered. |
| `UserManagementController` `/api/admin/users` | GET/POST `/`; PUT `/{userId}`; PUT `/{userId}/status`; PUT `/{userId}/department`; POST `/{userId}/password/reset` | Admin only. |

`PagedResult<T>` is shared by dataset, task, draft, generation and comparison endpoints; fields are `items`, `page`, `size`, `totalItems`, `totalPages` (see record source). Bounds differ by service; do not assume one global maximum.

## 5. DTOs, enum and module dependencies

Key DTO and enum sources:

- Dataset/case/turn/source: `application/EvaluationDatasetDtos.java` (`ScopeMode`, `DatasetStatus`, `Difficulty`, `ExpectedAnswerBehavior`, `VersionPolicy`, `ImportStrategy`, `ChatRoute`).
- Task/results/review: `application/EvaluationTaskDtos.java` (`TaskStatus`, `ExecutionStatus`, `ScoreStatus`, `ScoringMode`, `ReviewOutcome`).
- Strategy/dimensions: `application/EvaluationPolicyService.java` (`PolicyInput`, `DimensionConfig`, `PolicyView`, `Validation`).
- Drafts: `application/EvaluationCaseDraftService.java` request records and `ReviewDecision`.
- Generation: `application/EvaluationGenerationService.java` request records and internal snapshot/diagnostic maps.
- Comparison: `application/EvaluationAnalyticsService.java` (`CreateComparison`).

Dependency flow: dataset + ACL/KB/document records → task snapshot → actual `ChatService` call per turn (with an isolated evaluation conversation) → persisted turn result/Trace/source match → evaluator registry (`EvaluationEngine`) → aggregator/policy snapshot → report/comparison. Draft sources (chat history, task result, manual/import/AI generation) converge at `EvaluationCaseDraftService` and publish through `EvaluationDatasetService`; generation is not a parallel formal-case store. Judge/embedding scoring is downstream and cannot feed the answer-generation input.

## 6. Database and configuration baseline

### 6.1 Flyway files found

V1–V14 concern existing identity/model/document/metadata, V15+ evaluation:

| Version | File | Evaluation objects evidenced by SQL |
|---|---|---|
| V15 | `V15__evaluation_dataset_management.sql` | `rag_evaluation_datasets`, dataset-KB relation, cases, turns, expected sources; uniqueness/indexes for dataset/code, case/turn index and sources. |
| V16 | `V16__evaluation_tasks.sql` | tasks, capacity lock, case/turn snapshots, case/turn results, review records; task/status/result indexes and constraints. |
| V17 | `V17__evaluation_policies.sql` | policies, policy dimensions; task policy ID/revision/snapshot columns and FK/index; turn scoring-status constraint. |
| V18 | `V18__evaluation_comparisons.sql` | comparison records and task association snapshots. |
| V19 | `V19__evaluation_case_drafts.sql` | drafts, append-only draft review records; origin/idempotency/revision/share fields and indexes. |
| V20 | `V20__evaluation_generation_tasks.sql` | generation tasks and batches; config/source/model snapshots, counters, batch data and status/indexes. |
| V21 | `V21__evaluation_generation_semantic_sampling.sql` | semantic risk count/status/embedding-call count plus semantic-status index on generation tasks. |

Latest source migration is V21. No migration conflict was found in the file names in this workspace. This is not evidence that a database has applied V21. Migration SQL is MySQL-specific (`CURRENT_TIMESTAMP(6)`, `AFTER`, etc.). Entity/SQL mapping is mostly direct JDBC, so Java “entity” parity is evaluated from SQL names and queries, not ORM annotations. No actual Flyway history table was readable in this audit.

### 6.2 Runtime configuration observed in source

`application.yml` defaults to port 8080; datasource defaults to local MySQL `rag_lab`; Flyway enabled, `classpath:db/migration`, validate-on-migrate true; Redis and Elasticsearch endpoints also configured. Do not start this app for audit because startup can migrate the configured database. Important evaluation controls include task/generation thread/queue/active limits, max cases/chunks/model calls/token budget, judge/embedding call caps, external-data authorization (`rag.evaluation.models.allow-external-data=false`), draft review/retention settings, semantic detection disabled by default, similarity threshold/candidate/call/text caps.

## 7. API-reference consistency and test coverage

### 7.1 Documentation comparison

`docs/decisions/api-reference.md` already contains detailed sections for dataset/case, tasks, policies, analytics/comparisons, drafts (including `shareOriginContent`), and generation (including semantic detection and seed). It is materially aligned with the current Controller roots and most route paths.

Source-level items to verify against individual table rows before treating the reference as exact contract:

1. Draft update’s `shareOriginContent` is a nullable **query parameter**, not a JSON body field; current source passes `@RequestParam(required=false) Boolean` to service. The docs currently show it in the query string, which is correct. `GET draft` includes this boolean in the map response.
2. Generation has 13 mappings including `/tasks/{id}/drafts`, `retry-failed`, and `copy`; confirm clients use all paths as distinct from `start?retryFailed=true`.
3. Analytics has separate task report endpoints for dimensions/groups/failures/performance/tokens/retrieval/behavior and comparison endpoints. Reports controller responses are maps, not strongly typed DTOs, so docs’ nested JSON fields are the practical schema and require regression checks.
4. Evaluator registry and dimension catalog include implemented and unavailable entries; a dimension being present in catalog/template is not proof of executable scoring. Frontend should use `implemented`, `availability`, and `unavailableReason`.
5. `ScoringMode` source enum is only `RULE_BASED`, while policy aggregation modes are separate (`RULE_ONLY`, `WEIGHTED`, `HARD_GATE_AND_WEIGHTED`). Documentation/UI must not conflate these enums.
6. Auth/permission descriptions are richer than per-method annotations: bearer filter protects `/api/**`; services enforce additional owner/institution/dataset/resource checks. “Authenticated” alone is insufficient to describe an operation’s effective authorization.

No definite source-only path/method mismatch was identified in the key evaluation sections inspected. This is a source comparison, not runtime route inspection. Since dynamic map responses are not generated from API schemas, API/DTO response drift remains possible and is not automatically checked by the current build.

### 7.2 Tests

There are 101 Java test source files. Existing coverage includes unit tests for dataset/task/policy/analytics/draft/generation/evaluator/service logic and many `@WebMvcTest`/controller tests. The majority are Mockito/local tests, not full application + actual database migrations. No actual provider model or production service test was performed here.

Prior full Surefire output currently reports 675 tests, 672 passed, 3 failed, 0 errors, 0 skipped. Failures are all `SearchTestServiceTest`:

- `globalChunkOutsideSelectedProfileReachesEvidenceAssessment` (expected outside hit in candidates/sources; actual source list empty).
- `globalKeywordEvidenceSurvivesEmptyDocumentCandidates` (expected hit; actual list empty).
- `scopedTestAndFormalAnswerUseSameCandidateAndChunkRanking` (diagnostic/formal expected hit; actual list empty).

The tests mock profile and Chunk providers and the actual `ChatService` path now applies scope/version, channel completion, fusion and evidence checks. The current assertion output alone does not distinguish stale test expectations, incomplete mock setup or a production retrieval issue. No assertion was edited in this audit. A clean historical checkout/baseline was not used, so “historical” origin cannot be independently proven from the current working tree.

Test categories actually present: unit and Mock-based service tests; Controller/WebMvc tests; limited document parser/overlap integration tests. Real database migration validation and real model validation: not verified. No production database was touched.

## 8. Runtime and migration verification

Source says `SERVER_PORT` defaults to 8080. A process was visible listening on 8080, but a read-only `GET http://127.0.0.1:8080/api/health` from this execution environment failed to connect immediately. Therefore current process identity/build hash, active API mappings and live health are **NOT_VERIFIED**. `/actuator/mappings` was not available through the failed connection. No current Flyway `schema_history` query succeeded; applied DB version is **NOT_VERIFIED**. No service was started and no DB migration was run.

## 9. Main findings and remaining gaps

1. The backend source has broad evaluation functionality and 106 evaluation-specific routes, but this is only a source baseline. Frontend availability must be checked against actual deployed artifact and auth/data permissions.
2. No dedicated global review queue or navigation permission catalogue exists in the inspected controllers. Frontend can build a review list by paging task results and filtering `REVIEW_REQUIRED`, but the data access flow is per task.
3. Some report and generation response contracts are `Map<String,Object>`, making field guarantees less compiler-enforced than record DTOs.
4. Current enum surface says scoring mode `RULE_BASED`; policy-based evaluator selection is represented by separate policy dimension configs. UI should avoid presenting the mode enum as a list of all scoring engines.
5. Semantic generation duplicate detection is optional and disabled by default. High similarity is not a duplicate verdict. Cross-language/same-topic false positives require review; the implementation has no semantic entailment classifier.
6. Seed makes sampling deterministic only for stable source version/scope/config/algorithm. External generation model output remains nondeterministic.
7. No-answer validation is bounded and cannot assert absence across the entire corpus; candidates require human review.
8. DB migration V21 and current applied schema remain unverified; do not treat source migration presence as deployed schema presence.
9. Full current automated test baseline has 3 failures described above; their root cause remains undetermined from this workspace execution.

## 10. Frontend endpoint handoff (source-backed)

Prioritize these paths for UI integration:

- Datasets/cases: `/api/evaluation-datasets` and nested `/cases`, `/imports`, `/export`, `/available-sources`.
- Tasks/results/reviews: `/api/evaluation-tasks`; results are turn-level and review is under result ID.
- Policies: `/api/evaluation-policies`; use capability endpoints before enabling a dimension and use `/compatibility` before task creation.
- Reports/experiments: `/api/evaluation-analytics`; report listing has no separate root, task list is reused.
- Drafts/history/regression: `/api/evaluation-case-drafts`; shareOriginContent is in detail response and nullable query on update.
- Generation: `/api/evaluation-generation`; task polling, generation draft list, and then existing draft review/publish endpoints.
- Model setup: `/api/admin/model-usage-types`, `/model-providers`, `/model-connections`, `/model-assignments`; admin only.
- Navigation identity: `/api/auth/me`; it returns account profile but does not enumerate feature permissions.

For each route, submit the latest response shape from the deployed build as the integration truth; use this document plus the Java DTO/controller sources to diagnose mismatches. Do not infer that a frontend page exists because its endpoint is present.

## 11. Source index

Primary audit sources:

- `src/main/java/com/example/raglab/api/EvaluationDatasetController.java`
- `src/main/java/com/example/raglab/api/EvaluationTaskController.java`
- `src/main/java/com/example/raglab/api/EvaluationPolicyController.java`
- `src/main/java/com/example/raglab/api/EvaluationAnalyticsController.java`
- `src/main/java/com/example/raglab/api/EvaluationCaseDraftController.java`
- `src/main/java/com/example/raglab/api/EvaluationGenerationController.java`
- `src/main/java/com/example/raglab/application/EvaluationDatasetDtos.java`
- `src/main/java/com/example/raglab/application/EvaluationTaskDtos.java`
- `src/main/java/com/example/raglab/application/EvaluationEngine.java`
- `src/main/java/com/example/raglab/application/EvaluationPolicyService.java`
- `src/main/java/com/example/raglab/application/EvaluationSemanticEvaluator.java`
- `src/main/java/com/example/raglab/application/EvaluationLlmJudgeEvaluator.java`
- `src/main/java/com/example/raglab/application/EvaluationCaseDraftService.java`
- `src/main/java/com/example/raglab/application/EvaluationGenerationService.java`
- `src/main/java/com/example/raglab/application/EvaluationAnalyticsService.java`
- `src/main/java/com/example/raglab/application/EvaluationTaskService.java`
- `src/main/java/com/example/raglab/application/ModelPurpose.java` / `ModelProvider.java`
- `src/main/java/com/example/raglab/infrastructure/auth/BearerAuthenticationFilter.java`
- `src/main/resources/db/migration/V15__evaluation_dataset_management.sql` through `V21__evaluation_generation_semantic_sampling.sql`
- `docs/decisions/api-reference.md` (read-only comparison)
- `src/test/java/com/example/raglab/application/SearchTestServiceTest.java`
