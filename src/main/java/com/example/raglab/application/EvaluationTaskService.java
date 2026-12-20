package com.example.raglab.application;

import static com.example.raglab.application.EvaluationDatasetDtos.*;
import static com.example.raglab.application.EvaluationTaskDtos.*;

import com.example.raglab.application.ConversationHistoryService.ConversationView;
import com.example.raglab.application.ConversationHistoryService.Turn;
import com.example.raglab.domain.SourceReference;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Creates immutable task snapshots, executes the production chat pipeline and stores rule results. */
@Service
public class EvaluationTaskService {
    private static final Logger log = LoggerFactory.getLogger(EvaluationTaskService.class);
    private static final String EVALUATOR_VERSION = "RULE_BASED_V1";
    private final JdbcTemplate jdbc;
    private final EvaluationDatasetService datasets;
    private final EvaluationTaskSettings settings;
    private final EvaluationEngine evaluationEngine;
    private final ChatService chat;
    private final ConversationHistoryService history;
    private final ChatTraceService traces;
    private final UserAccountStore users;
    private final AccessPolicyService access;
    private final DocumentMetadataQuery documents;
    private final ModelSelectionResolver models;
    private final VectorRetrievalSettings retrievalSettings;
    private final JsonMapper json = new JsonMapper();
    private final ThreadPoolExecutor taskExecutor;
    private final ScheduledExecutorService heartbeatExecutor;
    private final Map<String, TaskHandle> handles = new ConcurrentHashMap<>();
    private final Map<String,java.util.concurrent.atomic.AtomicInteger> evaluationJudgeCalls=new ConcurrentHashMap<>();
    private final Map<String,java.util.concurrent.atomic.AtomicInteger> evaluationEmbeddingCalls=new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Value("${rag.evaluation.scoring.max-judge-calls-per-task:500}") private int maxJudgeCallsPerTask;
    @org.springframework.beans.factory.annotation.Value("${rag.evaluation.scoring.max-embedding-calls-per-task:1000}") private int maxEmbeddingCallsPerTask;
    @org.springframework.beans.factory.annotation.Value("${rag.evaluation.models.allow-external-data:false}") private boolean externalEvaluationDataAuthorized;
    private final Semaphore casePermits;
    private final String nodeId = UUID.randomUUID().toString();
    private final String configuredEvidenceMode;
    private final int defaultTopK;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ChunkSearchService evaluationChunkSearch;

    public EvaluationTaskService(JdbcTemplate jdbc, EvaluationDatasetService datasets,
            EvaluationTaskSettings settings, EvaluationEngine evaluationEngine, ChatService chat,
            ConversationHistoryService history, ChatTraceService traces, UserAccountStore users,
            AccessPolicyService access, DocumentMetadataQuery documents, ModelSelectionResolver models,
            VectorRetrievalSettings retrievalSettings,
            @Value("${rag.evidence.mode:REVIEWED}") String configuredEvidenceMode,
            @Value("${rag.chat.default-top-k:5}") int defaultTopK) {
        this.jdbc = jdbc; this.datasets = datasets; this.settings = settings; this.evaluationEngine=evaluationEngine;
        this.chat = chat; this.history = history; this.traces = traces; this.users = users;
        this.access = access; this.documents = documents; this.models=models;this.retrievalSettings=retrievalSettings; this.configuredEvidenceMode = configuredEvidenceMode;
        this.defaultTopK = defaultTopK;
        this.casePermits=new Semaphore(settings.maxConcurrentCases(),true);
        ThreadFactory factory = runnable -> { Thread thread = new Thread(runnable, "rag-evaluation-task");
            thread.setDaemon(true); return thread; };
        this.taskExecutor = new ThreadPoolExecutor(settings.workers(), settings.workers(), 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(settings.queueCapacity()), factory, new ThreadPoolExecutor.AbortPolicy());
        this.heartbeatExecutor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"rag-evaluation-heartbeat");t.setDaemon(true);return t;});
    }

    @PostConstruct
    public void recoverInterruptedSingleNodeTasks() {
        heartbeatExecutor.scheduleAtFixedRate(this::heartbeatAndRecover,15,15,TimeUnit.SECONDS);
        heartbeatAndRecover();
    }

    @PreDestroy
    public void shutdown() {
        handles.values().forEach(TaskHandle::cancel);
        taskExecutor.shutdownNow();
        heartbeatExecutor.shutdownNow();
    }

    private void heartbeatAndRecover() {
        try {
            Timestamp timestamp=now();
            jdbc.update("UPDATE rag_evaluation_tasks SET updated_at=?,version=version+1 WHERE owner_node=? AND status IN ('QUEUED','RUNNING','CANCELLING')",timestamp,nodeId);
            int stale=jdbc.update("UPDATE rag_evaluation_tasks SET status='FAILED',failure_reason=?,finished_at=?,updated_at=?,version=version+1 WHERE owner_node<>? AND status IN ('QUEUED','RUNNING','CANCELLING') AND updated_at < DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 2 MINUTE)",
                    "Task owner heartbeat expired; completed turn results were retained",timestamp,timestamp,nodeId);
            if(stale>0) {
                jdbc.update("UPDATE rag_evaluation_case_results cr JOIN rag_evaluation_tasks t ON t.task_id=cr.task_id SET cr.status='ERROR',cr.error_code='TASK_OWNER_LOST',cr.error_message='Task owner heartbeat expired',cr.finished_at=? WHERE t.owner_node<>? AND t.status='FAILED' AND cr.status IN ('QUEUED','RUNNING')",timestamp,nodeId);
                fillUnstartedTurns("ERROR","TASK_OWNER_LOST","Task owner heartbeat expired",timestamp);
            }
        } catch(RuntimeException exception) {
            log.warn("Evaluation task heartbeat and stale-task recovery failed: errorType={}",exception.getClass().getSimpleName());
        }
    }

    public TaskMetadata metadata() {
        return new TaskMetadata(java.util.Arrays.stream(TaskStatus.values()).map(Enum::name).toList(),
                List.of("AUTO", "CHAT", "GENERAL", "DOCUMENT", "HYBRID", "UNCERTAIN"),
                List.of("DIRECT", "REVIEWED"), List.of("RULE_BASED"), settings.defaultConcurrency(),
                settings.maxConcurrency(),settings.maxConcurrentCases(), settings.maxTaskCases());
    }

    @Transactional
    public TaskView create(long userId, CreateTask request) {
        if (request == null) throw new IllegalArgumentException("Task body is required");
        AuthUser user = activeUser(userId);
        DatasetView dataset = datasets.get(userId, required(request.datasetId(), "datasetId"));
        if (dataset.status() != DatasetStatus.ACTIVE)
            throw new IllegalArgumentException("Evaluation dataset must be ACTIVE");
        String name = required(request.taskName(), "taskName");
        if (name.length() > 160) throw new IllegalArgumentException("taskName exceeds 160 characters");
        String description = request.description() == null ? "" : request.description().strip();
        if (description.length() > 2000) throw new IllegalArgumentException("description exceeds 2000 characters");
        int concurrency = request.concurrency() == null ? settings.defaultConcurrency() : request.concurrency();
        if (concurrency < 1 || concurrency > settings.maxConcurrency())
            throw new IllegalArgumentException("concurrency is outside the configured range");
        String questionMode = normalizeQuestionMode(request.questionMode());
        EvidenceProcessingMode evidenceMode = request.evidenceProcessingMode() == null
                ? EvidenceProcessingMode.parse(configuredEvidenceMode) : request.evidenceProcessingMode();
        ScoringMode scoringMode = request.scoringMode() == null ? ScoringMode.RULE_BASED : request.scoringMode();
        List<CaseView> cases = selectCases(userId, dataset, request.caseIds());
        if (cases.isEmpty() || cases.size() > settings.maxTaskCases())
            throw new IllegalArgumentException("Task must contain between 1 and the configured maximum number of cases");
        List<CaseSnapshot> snapshots = new ArrayList<>();
        int totalTurns = 0; int scoredTurns = 0;
        for (CaseView item : cases) {
            if (!item.enabled()) throw new IllegalArgumentException("Disabled cases cannot be scheduled: " + item.caseCode());
            if (item.turns().isEmpty() || item.turns().stream().noneMatch(TurnView::evaluationEnabled))
                throw new IllegalArgumentException("Each selected case must contain a scored turn: " + item.caseCode());
            for (TurnView turn : item.turns()) {
                validateExpectedSources(userId, dataset, turn);
                totalTurns++;
                if (turn.evaluationEnabled()) scoredTurns++;
            }
            snapshots.add(toSnapshot(item));
        }
        Map<String,Object> runtime = new LinkedHashMap<>(runtimeSnapshot(questionMode,evidenceMode));
        runtime.put("datasetRevision",dataset.revision());
        runtime.put("institutionId",user.departmentId()==null?"":user.departmentId());
        runtime.put("externalEvaluationDataAuthorized",externalEvaluationDataAuthorized);
        Map<String,Object> policySnapshot = request.evaluationPolicyId()==null || request.evaluationPolicyId().isBlank()
                ? Map.of() : loadExecutablePolicy(user, request.evaluationPolicyId());
        runtime.put("evaluationPolicy",policySnapshot);
        TaskSnapshot snapshot = new TaskSnapshot("1", dataset.scopeMode().name(), dataset.knowledgeBaseIds(),
                questionMode, evidenceMode.name(), scoringMode.name(), EVALUATOR_VERSION, List.copyOf(snapshots),runtime);
        return insertTask(user, dataset, name, description, concurrency, snapshot, totalTurns, scoredTurns);
    }

    private List<CaseView> selectCases(long userId, DatasetView dataset, List<String> requested) {
        List<String> ids;
        if (requested == null) {
            List<String> selected = new ArrayList<>();
            int page = 0;
            do {
                PagedResult<CaseSummary> results = datasets.listCases(userId, dataset.id(), page++, 100,
                        null, null, null, null, true, null, null, "sortOrder");
                results.items().stream().filter(CaseSummary::enabled).forEach(row -> selected.add(row.id()));
                if (results.items().isEmpty() || selected.size() >= results.totalElements()) break;
            } while (true);
            ids = selected;
        } else {
            ids = requested.stream().filter(java.util.Objects::nonNull).distinct().toList();
            if (ids.isEmpty() || ids.size() != requested.size()) throw new IllegalArgumentException("caseIds is empty, contains duplicates, or contains null values");
        }
        if (ids.size() > settings.maxTaskCases()) throw new IllegalArgumentException("Task case limit exceeded");
        return ids.stream().map(id -> datasets.getCase(userId, dataset.id(), id)).toList();
    }

    private void validateExpectedSources(long userId, DatasetView dataset, TurnView turn) {
        for (ExpectedSourceView source : turn.expectedSources()) {
            if (!source.available()) throw new IllegalArgumentException("Expected source is unavailable for turn " + turn.turnIndex());
            DocumentSummary document = access.requireReadDocument(userId, source.documentId());
            if (dataset.scopeMode() == ScopeMode.NOT_REQUIRED)
                throw new IllegalArgumentException("NOT_REQUIRED datasets cannot contain expected document sources");
            if (dataset.scopeMode() == ScopeMode.SPECIFIC && !dataset.knowledgeBaseIds().contains(document.knowledgeBaseId()))
                throw new AccessDeniedException();
        }
    }

    private TaskView insertTask(AuthUser user, DatasetView dataset, String name, String description,
            int concurrency, TaskSnapshot snapshot, int totalTurns, int scoredTurns) {
        String taskId = UUID.randomUUID().toString();
        Timestamp now = now();
        String snapshotJson = write(snapshot);
        Map<String,Object> policy= snapshot.runtimeSnapshot().get("evaluationPolicy") instanceof Map<?,?> map
                ? (Map<String,Object>)map : Map.of();
        jdbc.update("INSERT INTO rag_evaluation_tasks (task_id,task_name,description,dataset_id,dataset_name_snapshot,"
                        + "dataset_revision,institution_id,created_by,status,question_mode,evidence_mode,scoring_mode,"
                        + "evaluation_policy_id,evaluation_policy_revision,evaluation_policy_snapshot_json,"
                        + "concurrency,total_cases,total_turns,total_scored_turns,snapshot_json,owner_node,created_at,updated_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,'CREATED',?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                taskId, name, description, dataset.id(), dataset.name(), dataset.revision(), user.departmentId(),
                user.userId(), snapshot.questionMode(), snapshot.evidenceProcessingMode(), snapshot.scoringMode(),
                policy.isEmpty()?null:policy.get("policyId"),policy.isEmpty()?null:policy.get("revision"),
                policy.isEmpty()?null:write(policy),concurrency, snapshot.cases().size(), totalTurns, scoredTurns, snapshotJson, nodeId, now, now);
        for (CaseSnapshot caseSnapshot : snapshot.cases()) {
            String caseSnapshotId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO rag_evaluation_case_snapshots (case_snapshot_id,task_id,original_case_id,case_code,"
                            + "name,difficulty,tags_json,sort_order,turn_count,snapshot_json) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    caseSnapshotId, taskId, caseSnapshot.originalCaseId(), caseSnapshot.caseCode(), caseSnapshot.name(),
                    caseSnapshot.difficulty(), write(caseSnapshot.tags()), caseSnapshot.sortOrder(),
                    caseSnapshot.turns().size(), write(caseSnapshot));
            String caseResultId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO rag_evaluation_case_results (case_result_id,task_id,case_snapshot_id,status) "
                    + "VALUES (?,?,?,'QUEUED')", caseResultId, taskId, caseSnapshotId);
            for (TurnSnapshot turn : caseSnapshot.turns()) {
                jdbc.update("INSERT INTO rag_evaluation_turn_snapshots (turn_snapshot_id,task_id,case_snapshot_id,"
                                + "original_turn_id,turn_index,evaluation_enabled,snapshot_json) VALUES (?,?,?,?,?,?,?)",
                        UUID.randomUUID().toString(), taskId, caseSnapshotId, turn.originalTurnId(), turn.turnIndex(),
                        turn.evaluationEnabled(), write(turn));
            }
        }
        return get(user.userId(), taskId);
    }

    private CaseSnapshot toSnapshot(CaseView item) {
        return new CaseSnapshot(item.id(), item.caseCode(), item.name(), item.difficulty().name(), item.tags(),
                item.sortOrder(), item.turns().stream().map(turn -> new TurnSnapshot(turn.id(), turn.turnIndex(),
                        turn.question(), turn.evaluationEnabled(), turn.referenceAnswer(),
                        turn.expectedAnswerBehavior() == null ? null : turn.expectedAnswerBehavior().name(),
                        turn.expectedRoute() == null ? null : turn.expectedRoute().name(), turn.requiredKeywords(),
                        turn.forbiddenKeywords(), turn.referenceFacts(), turn.notes(), turn.expectedSources())).toList());
    }

    private Map<String,Object> runtimeSnapshot(String questionMode,EvidenceProcessingMode evidenceMode) {
        Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("capturedAt",Instant.now().toString());
        snapshot.put("defaultTopK",defaultTopK);snapshot.put("questionMode",questionMode);
        snapshot.put("evidenceProcessingMode",evidenceMode.name());snapshot.put("scoringMode","RULE_BASED");
        snapshot.put("retrievalThresholds",Map.of("normalVectorMinScore",retrievalSettings.minimumScore(),
                "directFallbackEnabled",retrievalSettings.fallbackEnabled(),
                "directFallbackMinScore",retrievalSettings.fallbackMinimumScore(),
                "directFallbackTopK",retrievalSettings.fallbackTopK(),
                "reviewSupplementalEnabled",retrievalSettings.reviewSupplementalEnabled(),
                "reviewSupplementalMinScore",retrievalSettings.reviewSupplementalMinimumScore(),
                "reviewSupplementalMaxCandidates",retrievalSettings.reviewSupplementalMaximumCandidates()));
        snapshot.put("modelAssignmentsCapture","Best-effort task-creation snapshot; actual model per stage is recorded in turn diagnostics");
        Map<String,Object> assignments=new LinkedHashMap<>();
        for(ModelPurpose purpose:ModelPurpose.values()) {
            try { var model=models.resolve(purpose);assignments.put(purpose.name(),model.<Object>map(value->Map.of(
                    "purpose",value.usageType().name(),"provider",value.provider().name(),"modelId",value.modelId()))
                    .orElse(Map.of("status","NOT_RESOLVED"))); }
            catch(RuntimeException unavailable){assignments.put(purpose.name(),Map.of("status","SNAPSHOT_UNAVAILABLE"));}
        }
        snapshot.put("modelAssignments",assignments);snapshot.put("runtimeParameters","Per-request actual models, token usage and prompt diagnostics are captured when available");
        return Map.copyOf(snapshot);
    }

    private Map<String,Object> loadExecutablePolicy(AuthUser user,String policyId) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM rag_evaluation_policies WHERE policy_id=? AND institution_id <=> ?",policyId,user.departmentId());
        if(rows.isEmpty())throw new AccessDeniedException();Map<String,Object> policy=rows.get(0);
        if(!"ACTIVE".equals(policy.get("status")))throw new IllegalArgumentException("Evaluation policy must be ACTIVE");
        List<Map<String,Object>> dimensions=jdbc.queryForList("SELECT dimension_code,evaluator_code,enabled,required,weight,pass_threshold,hard_gate,sort_order,configuration_json FROM rag_evaluation_policy_dimensions WHERE policy_id=? ORDER BY sort_order",policyId);
        if(dimensions.isEmpty())throw new IllegalArgumentException("Evaluation policy has no dimensions");
        for(Map<String,Object> dimension:dimensions)if(Boolean.TRUE.equals(dimension.get("enabled"))){
            String evaluator=String.valueOf(dimension.get("evaluator_code"));String code=String.valueOf(dimension.get("dimension_code"));
            boolean supported=("RULE_BASED".equals(evaluator)&&List.of("ANSWER_CORRECTNESS","ANSWER_BEHAVIOR","SOURCE_MATCH","CITATION_ACCURACY","ROUTE_MATCH","KEYWORD_MATCH").contains(code))
                    ||("RETRIEVAL_METRICS".equals(evaluator)&&List.of("RETRIEVAL_RECALL","MRR").contains(code))
                    ||("EMBEDDING_SIMILARITY".equals(evaluator)&&List.of("SEMANTIC_SIMILARITY","QUESTION_ANSWER_SIMILARITY").contains(code))
                    ||("LLM_JUDGE".equals(evaluator)&&List.of("ANSWER_CORRECTNESS","FAITHFULNESS","ANSWER_COMPLETENESS","ANSWER_RELEVANCE","CITATION_ACCURACY","CITATION_SUPPORT","HALLUCINATION","ANSWER_BEHAVIOR","CONTEXT_CONSISTENCY").contains(code));
            if(!supported)throw new IllegalArgumentException("Evaluation dimension/evaluator is not executable: "+code+"/"+evaluator);
            if(Boolean.TRUE.equals(dimension.get("required"))&&"LLM_JUDGE".equals(evaluator)&&!modelUsableForEvaluation(ModelPurpose.EVALUATION_JUDGE))throw new IllegalArgumentException("Required evaluation judge model is unavailable or external data transfer is disabled");
            if(Boolean.TRUE.equals(dimension.get("required"))&&"EMBEDDING_SIMILARITY".equals(evaluator)&&!modelUsableForEvaluation(ModelPurpose.EMBEDDING))throw new IllegalArgumentException("Required embedding model is unavailable or external data transfer is disabled");
        }
        Map<String,Object> immutable=new LinkedHashMap<>();immutable.put("policyId",policyId);immutable.put("revision",((Number)policy.get("revision")).longValue());
        immutable.put("code",String.valueOf(policy.get("code")));immutable.put("name",String.valueOf(policy.get("name")));
        immutable.put("aggregationMode",String.valueOf(policy.get("aggregation_mode")));
        immutable.put("missingMetricPolicy",String.valueOf(policy.get("missing_metric_policy")));
        immutable.put("reviewPolicy",String.valueOf(policy.get("review_policy")));immutable.put("overallPassThreshold",policy.get("overall_pass_threshold"));
        immutable.put("scoringConfigurationVersion","EVALUATION_POLICY_V1");
        immutable.put("dimensions",dimensions.stream().map(d->{Map<String,Object> copy=new LinkedHashMap<>(d);Object rawConfiguration=copy.remove("configuration_json");copy.put("configuration",rawConfiguration instanceof String text?readMap(text):Map.of());String evaluatorCode=String.valueOf(d.get("evaluator_code"));copy.put("evaluatorVersion",evaluationEngine.registry().stream().filter(e->e.code().equals(evaluatorCode)).map(EvaluationEngine.EvaluatorDescriptor::version).findFirst().orElse("NOT_REGISTERED"));return java.util.Collections.unmodifiableMap(copy);}).toList());
        return java.util.Collections.unmodifiableMap(immutable);
    }

    @org.springframework.beans.factory.annotation.Value("${rag.evaluation.models.allow-external-data:false}")
    private boolean evaluationExternalDataAllowed;
    private boolean modelUsableForEvaluation(ModelPurpose purpose){
        ModelResolution r=models.resolveDetailed(purpose);
        return r.model().filter(m->m.provider().supports(purpose))
                .filter(m->purpose!=ModelPurpose.EMBEDDING||List.of(ModelProvider.CLOUDFLARE,ModelProvider.OPENAI,ModelProvider.DASHSCOPE).contains(m.provider()))
                .filter(m->evaluationExternalDataAllowed).isPresent();
    }

    public PagedResult<TaskView> list(long userId, int page, int size, String query, TaskStatus status) {
        validatePage(page, size); AuthUser user = activeUser(userId);
        String scope = user.isAdmin() ? "1=1" : "institution_id <=> ?";
        List<Object> args = new ArrayList<>(); if (!user.isAdmin()) args.add(user.departmentId());
        String text = query == null || query.isBlank() ? null : query.strip();
        args.add(text); args.add(text); args.add(status == null ? null : status.name()); args.add(status == null ? null : status.name());
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_tasks WHERE " + scope
                + " AND (? IS NULL OR LOCATE(LOWER(?),LOWER(task_name))>0) AND (? IS NULL OR status=?)", Long.class, args.toArray());
        args.add(size); args.add((long)page*size);
        List<TaskView> rows = jdbc.query("SELECT * FROM rag_evaluation_tasks WHERE " + scope
                + " AND (? IS NULL OR LOCATE(LOWER(?),LOWER(task_name))>0) AND (? IS NULL OR status=?) "
                + "ORDER BY created_at DESC,task_id LIMIT ? OFFSET ?", this::mapTaskRow, args.toArray());
        return PagedResult.of(rows, page, size, total == null ? 0 : total);
    }

    public TaskView get(long userId, String taskId) { return mapTask(taskRow(userId, taskId)); }
    public TaskSnapshot snapshot(long userId, String taskId) {
        return sanitizeSnapshot(userId,rawSnapshot(userId,taskId));
    }
    private TaskSnapshot rawSnapshot(long userId,String taskId){return read(String.valueOf(taskRow(userId,taskId).get("snapshot_json")),TaskSnapshot.class);}

    @Transactional
    public TaskView start(long userId, String taskId) {
        TaskView task = get(userId, taskId);
        if (task.status() != TaskStatus.CREATED) {
            if (task.status() == TaskStatus.QUEUED || task.status() == TaskStatus.RUNNING) return task;
            throw new IllegalArgumentException("Only CREATED tasks can be started");
        }
        activeUser(userId);
        // Once created, execution uses its immutable snapshot; only current user and content permissions are revalidated.
        revalidateSnapshotPermissions(userId, rawSnapshot(userId, taskId));
        jdbc.queryForObject("SELECT capacity_id FROM rag_evaluation_task_capacity_lock WHERE capacity_id=1 FOR UPDATE",Integer.class);
        Long active = jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_tasks WHERE status IN ('QUEUED','RUNNING','CANCELLING')",
                Long.class);
        if (active != null && active >= settings.maxActiveTasks()) throw new EvaluationQueueFullException("Maximum active evaluation tasks reached");
        int changed = jdbc.update("UPDATE rag_evaluation_tasks SET status='QUEUED',updated_at=?,version=version+1 "
                + "WHERE task_id=? AND status='CREATED'", now(), taskId);
        if (changed == 0) return get(userId, taskId);
        TaskHandle handle = new TaskHandle(); handles.put(taskId, handle);
        Runnable submit = () -> {
            try {
                Future<?> future = taskExecutor.submit(() -> runTask(taskId, userId, handle));
                handle.taskFuture = future;
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                handles.remove(taskId);
                jdbc.update("UPDATE rag_evaluation_tasks SET status='FAILED',failure_reason=?,finished_at=?,updated_at=?,version=version+1 WHERE task_id=? AND status='QUEUED'",
                        "Evaluation worker queue is full", now(), now(), taskId);
                log.warn("Evaluation task was not queued: taskId={}, reason=WORKER_QUEUE_FULL", taskId);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { submit.run(); }
                @Override public void afterCompletion(int status) {
                    if(status!=STATUS_COMMITTED)handles.remove(taskId,handle);
                }
            });
        } else {
            submit.run();
        }
        return get(userId, taskId);
    }

    @Transactional
    public TaskView cancel(long userId, String taskId) {
        TaskView task = get(userId, taskId);
        if (task.status() == TaskStatus.CREATED || task.status() == TaskStatus.QUEUED) {
            int updated = jdbc.update("UPDATE rag_evaluation_tasks SET status='CANCELLED',finished_at=?,updated_at=?,version=version+1 WHERE task_id=? AND status IN ('CREATED','QUEUED')",
                    now(), now(), taskId);
            TaskHandle handle = handles.get(taskId); if (handle != null) handle.cancel();
            if (updated > 0) {
                jdbc.update("UPDATE rag_evaluation_case_results SET status='CANCELLED',finished_at=? WHERE task_id=? AND status='QUEUED'", now(), taskId);
                fillTaskTurns(taskId,"CANCELLED","TASK_CANCELLED","Task cancelled before execution");
                handles.remove(taskId);
            }
        } else if (task.status() == TaskStatus.RUNNING) {
            jdbc.update("UPDATE rag_evaluation_tasks SET status='CANCELLING',updated_at=?,version=version+1 WHERE task_id=? AND status='RUNNING'", now(), taskId);
            TaskHandle handle = handles.get(taskId); if (handle != null) handle.cancel();
        }
        return get(userId, taskId);
    }

    @Transactional
    public TaskView rerun(long userId, String taskId, RerunTask request) {
        TaskView old = get(userId, taskId); activeUser(userId);
        TaskSnapshot source = rawSnapshot(userId, taskId);
        if (request != null && request.useLatestDataset()) {
            List<String> caseIds = source.cases().stream().map(CaseSnapshot::originalCaseId).toList();
            TaskView latest=create(userId, new CreateTask(request.taskName() == null ? old.taskName() + " (rerun)" : request.taskName(),
                    old.description(), old.datasetId(), caseIds, old.questionMode(), old.evidenceProcessingMode(),
                    old.concurrency(), old.scoringMode(),request.evaluationPolicyId()));
            if(request.evaluationPolicyId()==null&&old.evaluationPolicyId()!=null&&!old.evaluationPolicyId().isBlank()){
                TaskSnapshot latestSnapshot=rawSnapshot(userId,latest.id());Map<String,Object> runtime=new LinkedHashMap<>(latestSnapshot.runtimeSnapshot());
                Object originalPolicy=source.runtimeSnapshot().get("evaluationPolicy");runtime.put("evaluationPolicy",originalPolicy==null?Map.of():originalPolicy);
                TaskSnapshot pinned=new TaskSnapshot(latestSnapshot.schemaVersion(),latestSnapshot.datasetScopeMode(),latestSnapshot.knowledgeBaseIds(),latestSnapshot.questionMode(),latestSnapshot.evidenceProcessingMode(),latestSnapshot.scoringMode(),latestSnapshot.evaluatorVersion(),latestSnapshot.cases(),runtime);
                Map<String,Object> policy=originalPolicy instanceof Map<?,?> map?(Map<String,Object>)map:Map.of();
                jdbc.update("UPDATE rag_evaluation_tasks SET snapshot_json=?,evaluation_policy_id=?,evaluation_policy_revision=?,evaluation_policy_snapshot_json=?,updated_at=? WHERE task_id=? AND status='CREATED'",
                        write(pinned),old.evaluationPolicyId(),old.evaluationPolicyRevision(),policy.isEmpty()?null:write(policy),now(),latest.id());
                return get(userId,latest.id());
            }
            return latest;
        }
        revalidateSnapshotPermissions(userId, source);
        String newName = request == null || request.taskName() == null ? old.taskName() + " (rerun)" : request.taskName();
        int turns = source.cases().stream().mapToInt(c -> c.turns().size()).sum();
        int scored = (int)source.cases().stream().flatMap(c -> c.turns().stream()).filter(TurnSnapshot::evaluationEnabled).count();
        DatasetView snapshotDataset = new DatasetView(old.datasetId(), old.datasetNameSnapshot(), old.description(),
                old.institutionId(), old.createdBy(), ScopeMode.valueOf(source.datasetScopeMode()), DatasetStatus.DRAFT,
                old.datasetRevision(), source.knowledgeBaseIds(), source.cases().size(), source.cases().size(), turns,
                old.createdAt(), old.updatedAt());
        TaskSnapshot rerunSnapshot=source;
        if(request!=null&&request.evaluationPolicyId()!=null&&!request.evaluationPolicyId().isBlank()){
            Map<String,Object> runtime=new LinkedHashMap<>(source.runtimeSnapshot());runtime.put("evaluationPolicy",loadExecutablePolicy(activeUser(userId),request.evaluationPolicyId()));
            rerunSnapshot=new TaskSnapshot(source.schemaVersion(),source.datasetScopeMode(),source.knowledgeBaseIds(),source.questionMode(),source.evidenceProcessingMode(),source.scoringMode(),source.evaluatorVersion(),source.cases(),runtime);
        }
        return insertTask(activeUser(userId), snapshotDataset, newName, old.description(), old.concurrency(),
                rerunSnapshot, turns, scored);
    }

    @Transactional
    public void delete(long userId, String taskId) {
        TaskView task = get(userId, taskId);
        if (task.status() == TaskStatus.RUNNING || task.status() == TaskStatus.QUEUED || task.status() == TaskStatus.CANCELLING)
            throw new IllegalArgumentException("Active tasks cannot be deleted");
        Long comparisons=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_comparison_tasks WHERE task_id=?",Long.class,taskId);
        if(comparisons!=null&&comparisons>0)throw new IllegalArgumentException("Tasks referenced by saved comparisons cannot be deleted");
        jdbc.update("DELETE FROM rag_evaluation_tasks WHERE task_id=?", taskId);
    }

    public TaskProgress progress(long userId, String taskId) {
        TaskView task = get(userId, taskId);
        return new TaskProgress(task.id(), task.status(), task.totalCases(), task.totalTurns(), task.completedCases(),
                task.completedTurns(), task.passedCount(), task.failedCount(), task.reviewRequiredCount(),
                task.errorCount(), task.skippedCount(), task.cancelledCount(), task.updatedAt());
    }

    public PagedResult<TurnResultView> caseResults(long userId, String taskId, int page, int size,
            String caseCode, String scoringStatus, String executionStatus) {
        validatePage(page, size); taskRow(userId, taskId);
        List<Object> args = new ArrayList<>(List.of(taskId));
        args.add(caseCode); args.add(caseCode); args.add(scoringStatus); args.add(scoringStatus);
        args.add(executionStatus); args.add(executionStatus);
        String where = "r.task_id=? AND (? IS NULL OR s.case_code=?) AND (? IS NULL OR r.scoring_status=?) AND (? IS NULL OR r.execution_status=?)";
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id JOIN rag_evaluation_case_snapshots s ON s.case_snapshot_id=ts.case_snapshot_id WHERE " + where,
                Long.class,args.toArray());
        args.add(size); args.add((long)page*size);
        List<TurnResultView> rows = jdbc.query("SELECT r.*,s.case_code,s.name case_name,ts.snapshot_json expected_snapshot_json FROM rag_evaluation_turn_results r "
                + "JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id JOIN rag_evaluation_case_snapshots s ON s.case_snapshot_id=ts.case_snapshot_id WHERE "
                + where + " ORDER BY s.sort_order,s.case_code,r.turn_index LIMIT ? OFFSET ?", this::mapTurnResult, args.toArray());
        return PagedResult.of(rows.stream().map(row->sanitizeResult(userId,row)).toList(),page,size,total==null?0:total);
    }

    public List<TurnResultView> caseDetail(long userId, String taskId, String caseResultId) {
        taskRow(userId,taskId);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_case_results WHERE task_id=? AND case_result_id=?",Long.class,taskId,caseResultId)==0)
            throw new IllegalArgumentException("Evaluation case result was not found");
        return jdbc.query("SELECT r.*,s.case_code,s.name case_name,ts.snapshot_json expected_snapshot_json FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id JOIN rag_evaluation_case_snapshots s ON s.case_snapshot_id=ts.case_snapshot_id WHERE r.case_result_id=? ORDER BY r.turn_index",
                this::mapTurnResult,caseResultId).stream().map(row->sanitizeResult(userId,row)).toList();
    }

    public TurnResultView turnDetail(long userId,String taskId,String resultId) {
        taskRow(userId,taskId);
        return jdbc.query("SELECT r.*,s.case_code,s.name case_name,ts.snapshot_json expected_snapshot_json FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id JOIN rag_evaluation_case_snapshots s ON s.case_snapshot_id=ts.case_snapshot_id WHERE r.task_id=? AND r.turn_result_id=?",
                this::mapTurnResult,taskId,resultId).stream().findFirst().map(row->sanitizeResult(userId,row)).orElseThrow(()->new IllegalArgumentException("Evaluation turn result was not found"));
    }

    public TaskReport report(long userId,String taskId) {
        TaskView task=get(userId,taskId);
        List<ResultData> rows=jdbc.query("SELECT r.scoring_status,r.execution_status,r.actual_route,r.actual_answer_behavior,r.duration_ms,r.first_token_ms,r.prompt_tokens,r.completion_tokens,r.total_tokens,r.model_call_count,r.scoring_details_json,r.actual_retrieved_sources_json,r.actual_context_sources_json,r.actual_cited_sources_json,r.trace_summary_json,ts.snapshot_json FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id WHERE r.task_id=? ORDER BY r.started_at",(rs,n)->new ResultData(rs.getString("scoring_status"),rs.getString("execution_status"),rs.getString("actual_route"),rs.getString("actual_answer_behavior"),nullableLong(rs,"duration_ms"),nullableLong(rs,"first_token_ms"),nullableLong(rs,"prompt_tokens"),nullableLong(rs,"completion_tokens"),nullableLong(rs,"total_tokens"),nullableInt(rs,"model_call_count"),rs.getString("scoring_details_json"),rs.getString("actual_retrieved_sources_json"),rs.getString("actual_context_sources_json"),rs.getString("actual_cited_sources_json"),rs.getString("trace_summary_json"),rs.getString("snapshot_json")),taskId);
        Map<String,Long> counts=new LinkedHashMap<>();
        for(String status:List.of("PASS","FAIL","REVIEW_REQUIRED","ERROR","SKIPPED"))
            counts.put(status,rows.stream().filter(r->status.equals(r.scoreStatus)).count());
        for(String status:List.of("SUCCESS","ERROR","SKIPPED","CANCELLED"))
            counts.put("EXECUTION_"+status,rows.stream().filter(r->status.equals(r.executionStatus)).count());
        Map<String,String> latestOutcomes=new HashMap<>();
        jdbc.query("SELECT turn_result_id,outcome FROM rag_evaluation_reviews WHERE task_id=? ORDER BY turn_result_id,created_at DESC,review_id DESC",
                rs->{latestOutcomes.putIfAbsent(rs.getString(1),rs.getString(2));},taskId);
        counts.put("HUMAN_REVIEWED",(long)latestOutcomes.size());
        counts.put("HUMAN_REVIEW_PASS",latestOutcomes.values().stream().filter("PASS"::equals).count());
        counts.put("HUMAN_REVIEW_FAIL",latestOutcomes.values().stream().filter("FAIL"::equals).count());
        counts.put("EXPECTED_REFUSAL_TECHNICAL_FAILURES",rows.stream().filter(row->"ERROR".equals(row.executionStatus))
                .map(row->read(row.turnSnapshot,TurnSnapshot.class)).filter(turn->"REFUSE".equals(turn.expectedAnswerBehavior())).count());
        Map<String,Metric> metrics=new LinkedHashMap<>();
        metrics.put("rulePassRate",ratio(rows.stream().filter(r->"PASS".equals(r.scoreStatus)).count(),rows.stream().filter(r->List.of("PASS","FAIL").contains(r.scoreStatus)).count()));
        metrics.put("technicalSuccessRate",ratio(rows.stream().filter(r->"SUCCESS".equals(r.executionStatus)).count(),rows.stream().filter(r->!"SKIPPED".equals(r.executionStatus)&&!"CANCELLED".equals(r.executionStatus)).count()));
        metrics.put("routeMatchRate",ruleRate(rows,"EXPECTED_ROUTE"));
        metrics.put("requiredKeywordRate",ruleRate(rows,"REQUIRED_KEYWORD"));
        metrics.put("forbiddenKeywordViolationRate",ruleRate(rows,"FORBIDDEN_KEYWORD",true));
        for(String stage:List.of("RETRIEVED","CONTEXT","CITED")) metrics.put("expectedSource"+stage,sourceRecall(rows,stage));
        for(int k:List.of(1,3,5,10)) {
            metrics.put("chunkRecallAt"+k,recallAt(rows,k,false));
            metrics.put("documentRecallAt"+k,recallAt(rows,k,true));
        }
        metrics.put("chunkMrr",mrr(rows,false));
        metrics.put("documentMrr",mrr(rows,true));
        metrics.put("correctRefusalRate",behaviorMetric(rows,true));
        metrics.put("incorrectRefusalRate",behaviorMetric(rows,false));
        metrics.put("meanDurationMs",mean(rows.stream().map(ResultData::duration).filter(java.util.Objects::nonNull).toList()));
        metrics.put("p50DurationMs",percentile(rows,50)); metrics.put("p95DurationMs",percentile(rows,95));
        metrics.put("maxDurationMs",max(rows)); metrics.put("meanFirstTokenMs",mean(rows.stream().map(ResultData::firstToken).filter(v->v!=null&&v>=0).toList()));
        Long prompts=sumNullable(rows.stream().map(ResultData::promptTokens).toList());
        Long completions=sumNullable(rows.stream().map(ResultData::completionTokens).toList());
        Long totalTokens=sumNullable(rows.stream().map(ResultData::totalTokens).toList());
        metrics.put("promptTokens", prompts==null?na():metric(prompts,rows.stream().filter(r->r.promptTokens!=null).count()));
        metrics.put("completionTokens", completions==null?na():metric(completions,rows.stream().filter(r->r.completionTokens!=null).count()));
        metrics.put("totalTokens", totalTokens==null?na():metric(totalTokens,rows.stream().filter(r->r.totalTokens!=null).count()));
        Map<String,Long> scoringTotals=scoringTotals(rows);
        for(String key:List.of("evaluationJudgeCalls","evaluationEmbeddingRequests","evaluationJudgeDurationMs","evaluationEmbeddingDurationMs","evaluationJudgePromptTokens","evaluationJudgeCompletionTokens","evaluationJudgeReasoningTokens","evaluationJudgeTotalTokens")){Long value=scoringTotals.get(key);metrics.put(key,value==null?na():metric(value,scoringTotals.getOrDefault(key+"Samples",0L)));}
        Long elapsed=task.startedAt()==null||task.finishedAt()==null?null:task.finishedAt().toEpochMilli()-task.startedAt().toEpochMilli();
        metrics.put("taskDurationMs",elapsed==null?na():metric(elapsed,1));
        long executed=rows.stream().filter(r->List.of("SUCCESS","ERROR").contains(r.executionStatus)).count();
        Long observedModelCalls=rows.stream().anyMatch(r->r.modelCalls!=null)
                ?rows.stream().map(ResultData::modelCalls).filter(java.util.Objects::nonNull).mapToLong(Integer::longValue).sum():null;
        return new TaskReport(taskId,task.status(),task.totalCases(),task.totalTurns(),task.totalScoredTurns(),
                executed,observedModelCalls,metrics,counts,failureReasons(taskId),elapsed,Instant.now());
    }

    private Map<String,Long> scoringTotals(List<ResultData> rows){Map<String,Long> totals=new LinkedHashMap<>();Map<String,Long> known=new HashMap<>();long samples=0;for(ResultData row:rows){Map<String,Object> trace=readMap(row.traceSummary);Object raw=trace.get("evaluationAggregation");if(!(raw instanceof Map<?,?> aggregation)||!(aggregation.get("scoringDiagnostics") instanceof Map<?,?> scoring))continue;samples++;for(String key:List.of("evaluationJudgeCalls","evaluationEmbeddingRequests","evaluationJudgeDurationMs","evaluationEmbeddingDurationMs","evaluationJudgePromptTokens","evaluationJudgeCompletionTokens","evaluationJudgeReasoningTokens","evaluationJudgeTotalTokens")){String source=switch(key){case "evaluationJudgeCalls"->"judgeCallCount";case "evaluationEmbeddingRequests"->"embeddingRequestCount";case "evaluationJudgeDurationMs"->"judgeDurationMs";case "evaluationEmbeddingDurationMs"->"embeddingDurationMs";case "evaluationJudgePromptTokens"->"promptTokens";case "evaluationJudgeCompletionTokens"->"completionTokens";case "evaluationJudgeReasoningTokens"->"reasoningTokens";default->"totalTokens";};Object value=scoring.get(source);if(value instanceof Number n){totals.merge(key,n.longValue(),Long::sum);known.merge(key,1L,Long::sum);}}}
        if(samples==0)return Map.of();for(String key:List.of("evaluationJudgeCalls","evaluationEmbeddingRequests","evaluationJudgeDurationMs","evaluationEmbeddingDurationMs","evaluationJudgePromptTokens","evaluationJudgeCompletionTokens","evaluationJudgeReasoningTokens","evaluationJudgeTotalTokens"))if(known.containsKey(key))totals.put(key+"Samples",known.get(key));return totals;}

    @Transactional
    public ReviewRecord submitReview(long userId,String taskId,String turnResultId,SubmitReview review) {
        taskRow(userId,taskId); activeUser(userId);
        if(review==null||review.outcome()==null)throw new IllegalArgumentException("Review outcome is required");
        String notes=review.notes()==null?"":review.notes().strip();if(notes.length()>4000)throw new IllegalArgumentException("Review notes exceed 4000 characters");
        if(jdbc.update("INSERT INTO rag_evaluation_reviews (review_id,task_id,turn_result_id,reviewer_id,outcome,notes,created_at) SELECT ?,?,?,?, ?,?,? WHERE EXISTS (SELECT 1 FROM rag_evaluation_turn_results WHERE task_id=? AND turn_result_id=?)",
                UUID.randomUUID().toString(),taskId,turnResultId,userId,review.outcome().name(),notes,now(),taskId,turnResultId)==0)
            throw new IllegalArgumentException("Evaluation turn result was not found");
        return latestReview(turnResultId);
    }

    public List<ReviewRecord> reviews(long userId,String taskId,String turnResultId) {
        taskRow(userId,taskId);
        return jdbc.query("SELECT reviewer_id,outcome,notes,created_at FROM rag_evaluation_reviews WHERE task_id=? AND turn_result_id=? ORDER BY created_at,review_id",
                (rs,n)->new ReviewRecord(rs.getString("outcome"),rs.getString("notes"),rs.getLong("reviewer_id"),instant(rs,"created_at")),taskId,turnResultId);
    }

    private void runTask(String taskId,long userId,TaskHandle handle) {
        try {
            int changed=jdbc.update("UPDATE rag_evaluation_tasks SET status='RUNNING',started_at=COALESCE(started_at,?),updated_at=?,version=version+1 WHERE task_id=? AND status='QUEUED'",now(),now(),taskId);
            if(changed==0)return;
            TaskSnapshot snapshot=read(jdbc.queryForObject("SELECT snapshot_json FROM rag_evaluation_tasks WHERE task_id=?",String.class,taskId),TaskSnapshot.class);
            int concurrency=Math.min(snapshot.cases().size(),taskConcurrency(taskId));
            ThreadPoolExecutor caseExecutor=new ThreadPoolExecutor(concurrency,concurrency,0,TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(Math.max(1,concurrency)),
                    r->{Thread t=new Thread(r,"rag-evaluation-case");t.setDaemon(true);return t;},
                    new ThreadPoolExecutor.AbortPolicy());
            handle.caseExecutor=caseExecutor;
            CompletionService<Void> completion=new ExecutorCompletionService<>(caseExecutor);
            int nextCase=0,submitted=0,completed=0;
            while(nextCase<snapshot.cases().size()&&submitted-completed<concurrency&&!handle.cancelled.get()) {
                CaseSnapshot item=snapshot.cases().get(nextCase++);String resultId=caseResultId(taskId,item.originalCaseId());
                completion.submit(()->{runCase(taskId,userId,snapshot,item,resultId,handle);return null;});submitted++;
            }
            while(completed<submitted) {
                if(handle.cancelled.get())break;
                try { completion.take().get(); }
                catch(InterruptedException ex){Thread.currentThread().interrupt();handle.cancel();break;}
                catch(java.util.concurrent.ExecutionException ex){log.error("Evaluation case worker failed: taskId={}, causeType={}",taskId,rootType(ex));}
                completed++;
                while(nextCase<snapshot.cases().size()&&submitted-completed<concurrency&&!handle.cancelled.get()) {
                    CaseSnapshot item=snapshot.cases().get(nextCase++);String resultId=caseResultId(taskId,item.originalCaseId());
                    completion.submit(()->{runCase(taskId,userId,snapshot,item,resultId,handle);return null;});submitted++;
                }
            }
            caseExecutor.shutdownNow();
            if(handle.cancelled.get()) {
                jdbc.update("UPDATE rag_evaluation_case_results SET status='CANCELLED',finished_at=? WHERE task_id=? AND status IN ('QUEUED','RUNNING')",now(),taskId);
                fillTaskTurns(taskId,"CANCELLED","TASK_CANCELLED","Task cancelled before turn execution");
                jdbc.update("UPDATE rag_evaluation_tasks SET status='CANCELLED',cancelled_count=(SELECT COUNT(*) FROM rag_evaluation_case_results WHERE task_id=? AND status='CANCELLED'),finished_at=?,updated_at=?,version=version+1 WHERE task_id=? AND status IN ('RUNNING','CANCELLING')",taskId,now(),now(),taskId);
            } else {
                Long errors=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_case_results WHERE task_id=? AND status='ERROR'",Long.class,taskId);
                jdbc.update("UPDATE rag_evaluation_tasks SET status=?,finished_at=?,updated_at=?,version=version+1 WHERE task_id=? AND status='RUNNING'",
                        errors!=null&&errors>0?"COMPLETED_WITH_ERRORS":"COMPLETED",now(),now(),taskId);
            }
            updateProgress(taskId);
        } catch(RuntimeException ex) {
            jdbc.update("UPDATE rag_evaluation_tasks SET status='FAILED',failure_reason=?,finished_at=?,updated_at=?,version=version+1 WHERE task_id=? AND status IN ('QUEUED','RUNNING','CANCELLING')",
                    safeError(ex),now(),now(),taskId);
            log.error("Evaluation task failed: taskId={}, errorType={}",taskId,ex.getClass().getSimpleName());
        } finally { handles.remove(taskId);evaluationJudgeCalls.remove(taskId);evaluationEmbeddingCalls.remove(taskId); }
    }

    private int taskConcurrency(String taskId) { return jdbc.queryForObject("SELECT concurrency FROM rag_evaluation_tasks WHERE task_id=?",Integer.class,taskId); }

    private void runCase(String taskId,long userId,TaskSnapshot task,CaseSnapshot item,String caseResultId,TaskHandle handle) {
        if(handle.cancelled.get())return;
        try { casePermits.acquire(); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
        if(handle.cancelled.get()) { casePermits.release(); return; }
        Timestamp caseStart=now();
        long start=System.nanoTime();
        ConversationView conversation=null;boolean failed=false;int completed=0;
        try {
            jdbc.update("UPDATE rag_evaluation_case_results SET status='RUNNING',started_at=? WHERE case_result_id=? AND status='QUEUED'",caseStart,caseResultId);
            revalidateSnapshotPermissions(userId,task);
            conversation=history.create(userId);
            jdbc.update("UPDATE rag_evaluation_case_results SET evaluation_conversation_id=? WHERE case_result_id=?",
                    conversation.conversationId(),caseResultId);
            for(TurnSnapshot expected:item.turns()) {
                if(handle.cancelled.get()||Thread.currentThread().isInterrupted()) { saveSkipped(taskId,caseResultId,expected,"CANCELLED","Task cancelled");break; }
                try { executeTurn(taskId,userId,task,item,caseResultId,conversation.conversationId(),expected);completed++; }
                catch(RuntimeException ex) {
                    failed=true;saveExecutionError(taskId,caseResultId,expected,ex);
                    for(TurnSnapshot later:item.turns())if(later.turnIndex()>expected.turnIndex())saveSkipped(taskId,caseResultId,later,"SKIPPED","A preceding turn failed; history-dependent execution was skipped");
                    break;
                }
            }
        } catch(RuntimeException ex) {
            failed=true;
            log.warn("Evaluation case setup failed: taskId={}, caseCode={}, errorType={}",taskId,item.caseCode(),ex.getClass().getSimpleName());
            for(TurnSnapshot turn:item.turns()) if(!turnResultExists(taskId,turn.originalTurnId())) saveExecutionError(taskId,caseResultId,turn,ex);
        } finally {
            casePermits.release();
            if(conversation!=null) {
                try { history.delete(userId,conversation.conversationId()); traces.delete(userId,conversation.conversationId()); }
                catch(RuntimeException cleanup){log.warn("Temporary evaluation history cleanup failed: taskId={}, caseCode={}, errorType={}",taskId,item.caseCode(),cleanup.getClass().getSimpleName());}
            }
            String status=handle.cancelled.get()?"CANCELLED":failed?"ERROR":"COMPLETED";
            jdbc.update("UPDATE rag_evaluation_case_results SET status=?,finished_at=?,duration_ms=?,completed_turns=?,result_status=? WHERE case_result_id=?",
                    status,now(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),completed,caseScoringStatus(taskId,caseResultId),caseResultId);
            updateProgress(taskId);
        }
    }

    private void executeTurn(String taskId,long userId,TaskSnapshot task,CaseSnapshot item,String caseResultId,
            String conversationId,TurnSnapshot expected) {
        revalidateSnapshotPermissions(userId,task);
        Timestamp started=now();long begin=System.nanoTime();
        TurnCapture capture=new TurnCapture(begin);
        ChatMode mode="AUTO".equals(task.questionMode())?null:ChatMode.valueOf(task.questionMode());
        ChatRequest request=new ChatRequest(expected.question(),null,defaultTopK,null,null,mode,conversationId,null,null);
        List<String> scope=scopeDocuments(userId,task);
        try {
            chat.streamForEvaluation(request,userId,EvidenceProcessingMode.valueOf(task.evidenceProcessingMode()),
                    sources->capture.contextSources=sourceMaps(sources,"CONTEXT"),
                    token->{if(capture.firstTokenMs<0)capture.firstTokenMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);capture.answer.append(token);},
                    event->capture.accept(event),scope);
            Timestamp finished=now();long duration=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);
            String behavior=capture.behavior();
            List<SourceMatch> matches=matchSources(expected.expectedSources(),capture.retrievedSources,capture.contextSources,capture.citedSources);
            boolean technicalSuccess=!capture.technicalFailure();
            EvaluationEngine.EvaluationContext evaluationContext=new EvaluationEngine.EvaluationContext(task,
                    task.runtimeSnapshot().get("datasetRevision") instanceof Number revision?revision.longValue():null,
                    item,expected,priorTurnContext(taskId,caseResultId,expected.turnIndex()),expected.question(),rewrittenQuestion(capture.safeTrace()),capture.answer.toString(),capture.route,behavior,
                    technicalSuccess,capture.retrievedSources,capture.contextSources,capture.citedSources,matches,
                    traceDiagnostics(capture.safeTrace(),"evidence"),traceDiagnostics(capture.safeTrace(),"model"),duration,capture.firstTokenMs<0?null:capture.firstTokenMs,
                    capture.promptTokens,capture.completionTokens,Map.of("userId",userId,"institutionId",String.valueOf(task.runtimeSnapshot().getOrDefault("institutionId","")),"datasetScopeMode",task.datasetScopeMode(),"externalEvaluationDataAuthorized",Boolean.TRUE.equals(task.runtimeSnapshot().get("externalEvaluationDataAuthorized"))),
                    Map.of("events",capture.safeTrace()),evaluationEvidenceReader(userId));
            List<String> ruleDimensions=configuredDimensions(task);
            EvaluationRuleScorer.ScoringResult score=ruleDimensions!=null&&ruleDimensions.isEmpty()
                    ?new EvaluationRuleScorer.ScoringResult(ScoreStatus.REVIEW_REQUIRED,null,List.of())
                    :evaluationEngine.evaluateRuleBased(evaluationContext,ruleDimensions);
            List<EvaluationEngine.DimensionObservation> advancedDimensions=runAdvancedEvaluators(taskId,task,evaluationContext);
            Map<String,Object> aggregation=aggregateConfiguredPolicy(task,expected,score,matches,advancedDimensions);
            if(aggregation!=null) {
                List<String> ruleCodes=aggregation.get("ruleCodes") instanceof List<?> codes?codes.stream().map(String::valueOf).toList():List.of();
                List<RuleResult> selectedDetails=score.details().stream().filter(rule->ruleCodes.contains(rule.ruleCode())).toList();
                score=new EvaluationRuleScorer.ScoringResult(
                    ScoreStatus.valueOf(String.valueOf(aggregation.get("status"))),
                    aggregation.get("normalizedScore") instanceof Number n?n.doubleValue()*100:null,selectedDetails);
            }
            ScoreStatus scoreStatus=expected.evaluationEnabled()?score.status():ScoreStatus.SKIPPED;
            String executionStatus=technicalSuccess?"SUCCESS":"ERROR";
            String errorCode=technicalSuccess?null:capture.refusalReason;
            String errorMessage=technicalSuccess?null:"The chat pipeline completed with a technical failure state";
            String requestId=capture.requestId;
            jdbc.update("INSERT INTO rag_evaluation_turn_results (turn_result_id,task_id,case_result_id,turn_snapshot_id,turn_index,request_id,execution_status,actual_answer,actual_route,actual_answer_behavior,evidence_status,actual_retrieved_sources_json,actual_context_sources_json,actual_cited_sources_json,scoring_status,scoring_details_json,rule_score,duration_ms,first_token_ms,prompt_tokens,completion_tokens,total_tokens,model_call_count,trace_summary_json,error_code,error_message,started_at,finished_at) SELECT ?,?,?,turn_snapshot_id,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,? FROM rag_evaluation_turn_snapshots WHERE task_id=? AND original_turn_id=?",
                    UUID.randomUUID().toString(),taskId,caseResultId,expected.turnIndex(),requestId,executionStatus,capture.answer.toString(),capture.route,behavior,capture.evidenceStatus,
                    write(capture.retrievedSources),write(capture.contextSources),write(capture.citedSources),scoreStatus.name(),write(score.details()),score.score(),duration,capture.firstTokenMs<0?null:capture.firstTokenMs,
                    capture.promptTokens,capture.completionTokens,capture.totalTokens,capture.modelCalls,write(traceWithAggregation(capture.safeTrace(),aggregation)),errorCode,errorMessage,started,finished,taskId,expected.originalTurnId());
            updateProgress(taskId);
            if(!technicalSuccess)throw new EvaluationExecutionException(errorCode);
        } catch(RuntimeException ex) { throw ex; }
    }

    private List<EvaluationEngine.DimensionObservation> runAdvancedEvaluators(String taskId,TaskSnapshot task,EvaluationEngine.EvaluationContext context) {
        Object raw=task.runtimeSnapshot().get("evaluationPolicy");if(!(raw instanceof Map<?,?> policy)||!(policy.get("dimensions") instanceof List<?> dimensions))return List.of();
        List<EvaluationEngine.DimensionObservation> output=new ArrayList<>();List<String> judgeCodes=new ArrayList<>();
        if(!context.technicalSuccess())return dimensions.stream().filter(item->item instanceof Map<?,?> dim&&Boolean.TRUE.equals(dim.get("enabled"))&&!"RULE_BASED".equals(String.valueOf(dim.get("evaluator_code"))))
                .map(item->skippedDimension(String.valueOf(((Map<?,?>)item).get("dimension_code")),"ANSWER_EXECUTION_FAILED")).toList();
        for(Object entry:dimensions)if(entry instanceof Map<?,?> dim&&Boolean.TRUE.equals(dim.get("enabled"))){
            String evaluator=String.valueOf(dim.get("evaluator_code"));String code=String.valueOf(dim.get("dimension_code"));
            if("LLM_JUDGE".equals(evaluator)){judgeCodes.add(code);continue;}
            if("EMBEDDING_SIMILARITY".equals(evaluator)){
                if(Thread.currentThread().isInterrupted()){output.add(skippedDimension(code,"TASK_CANCELLED"));continue;}
                if(evaluationEmbeddingCalls.computeIfAbsent(taskId,k->new java.util.concurrent.atomic.AtomicInteger()).addAndGet(2)>maxEmbeddingCallsPerTask){output.add(budgetError(code,"EMBEDDING_SCORING_BUDGET_EXHAUSTED"));continue;}
                Map<String,Object> config=parseConfiguration(dim.get("configuration"));
                if("QUESTION_ANSWER_SIMILARITY".equals(code))config.put("mode","QUESTION_ANSWER");
                try{EvaluationEngine.EvaluatorOutput result=evaluationEngine.evaluate(evaluator,context,config);output.addAll(result.dimensions());}catch(RuntimeException ex){output.add(budgetError(code,"EMBEDDING_SCORING_FAILED:"+ex.getClass().getSimpleName()));}
            }
            if("RETRIEVAL_METRICS".equals(evaluator)){
                EvaluationEngine.EvaluatorOutput result=evaluationEngine.evaluate(evaluator,context,Map.of());
                result.dimensions().stream().filter(d->d.dimensionCode().equals(code)).forEach(output::add);
            }
        }
        if(!judgeCodes.isEmpty()){
            if(Thread.currentThread().isInterrupted())judgeCodes.forEach(code->output.add(skippedDimension(code,"TASK_CANCELLED")));
            else if(evaluationJudgeCalls.computeIfAbsent(taskId,k->new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet()>maxJudgeCallsPerTask)judgeCodes.forEach(code->output.add(budgetError(code,"JUDGE_CALL_BUDGET_EXHAUSTED")));
            else try{output.addAll(evaluationEngine.evaluate("LLM_JUDGE",context,Map.of("dimensionCodes",List.copyOf(judgeCodes))).dimensions());}catch(RuntimeException ex){judgeCodes.forEach(code->output.add(budgetError(code,"JUDGE_SCORING_FAILED:"+ex.getClass().getSimpleName())));}
        }
        return List.copyOf(output);
    }

    private EvaluationEngine.DimensionObservation budgetError(String code,String reason){return new EvaluationEngine.DimensionObservation(code,null,null,null,null,ScoreStatus.ERROR,reason,null,null,null,null,null);}
    private EvaluationEngine.DimensionObservation skippedDimension(String code,String reason){return new EvaluationEngine.DimensionObservation(code,null,null,null,null,ScoreStatus.SKIPPED,reason,null,null,null,null,null);}

    private Map<String,Object> parseConfiguration(Object value){if(value instanceof Map<?,?> map){Map<String,Object> result=new LinkedHashMap<>();map.forEach((k,v)->result.put(String.valueOf(k),v));return result;}if(value instanceof String jsonValue&&!jsonValue.isBlank()){try{return json.readValue(jsonValue,new TypeReference<Map<String,Object>>(){});}catch(Exception ignored){return new LinkedHashMap<>();}}return new LinkedHashMap<>();}

    private Map<String,Object> aggregateConfiguredPolicy(TaskSnapshot task,TurnSnapshot expected,EvaluationRuleScorer.ScoringResult score,List<SourceMatch> sourceMatches,List<EvaluationEngine.DimensionObservation> advancedDimensions) {
        Object raw=task.runtimeSnapshot().get("evaluationPolicy");if(!(raw instanceof Map<?,?> policy)||policy.isEmpty())return null;
        List<EvaluationPolicyAggregator.DimensionValue> values=new ArrayList<>();List<Map<String,Object>> dimensionDiagnostics=new ArrayList<>();List<String> includedRules=new ArrayList<>();
        Object configured=policy.get("dimensions");if(!(configured instanceof List<?> dimensions))return null;
        for(Object entry:dimensions)if(entry instanceof Map<?,?> dim&&Boolean.TRUE.equals(dim.get("enabled"))){
            String code=String.valueOf(dim.get("dimension_code"));List<RuleResult> related=score.details().stream().filter(rule->EvaluationEngine.dimensionFor(rule.ruleCode()).equals(code)).toList();related.forEach(rule->includedRules.add(rule.ruleCode()));
            long known=related.stream().filter(rule->rule.result()==ScoreStatus.PASS||rule.result()==ScoreStatus.FAIL).count();long passed=related.stream().filter(rule->rule.result()==ScoreStatus.PASS).count();
            Double normalized=known==0?null:(double)passed/known;boolean applicable=known>0;
            EvaluationEngine.DimensionObservation advanced=advancedDimensions.stream().filter(d->d.dimensionCode().equals(code)).findFirst().orElse(null);
            if(advanced!=null){
                normalized=advanced.normalizedScore();
                applicable=advanced.aggregationApplicable();
                if(!applicable)normalized=null;
                known=applicable?1:0;passed=advanced.status()==ScoreStatus.PASS?1:0;
            }
            if("MRR".equals(code)){List<SourceMatch> hits=sourceMatches.stream().filter(s->"RETRIEVED".equals(s.stage())&&s.matched()&&s.rank()!=null).toList();Integer best=hits.stream().map(SourceMatch::rank).min(Integer::compareTo).orElse(null);boolean hasExpected=!expected.expectedSources().isEmpty();normalized=hasExpected?(best==null?0.0:1.0/best):null;known=hasExpected?expected.expectedSources().size():0;passed=best==null?0:1;applicable=hasExpected;}
            double weight=number(dim.get("weight"),1.0);Double threshold=dim.get("pass_threshold") instanceof Number n?n.doubleValue():("RULE_ONLY".equals(policy.get("aggregationMode"))?1.0:null);
            boolean required=Boolean.TRUE.equals(dim.get("required"));boolean hard=Boolean.TRUE.equals(dim.get("hard_gate"));
            values.add(new EvaluationPolicyAggregator.DimensionValue(code,normalized,weight,threshold,required,hard,applicable));
            Map<String,Object> detail=new LinkedHashMap<>();detail.put("dimensionCode",code);detail.put("applicable",applicable);detail.put("normalizedScore",normalized);detail.put("passCount",passed);detail.put("scoredCount",known);detail.put("configuredThreshold",threshold);detail.put("configuredWeight",weight);detail.put("required",required);detail.put("hardGate",hard);
            if(advanced!=null){String evaluatorCode=String.valueOf(dim.get("evaluator_code"));detail.put("evaluatorCode",evaluatorCode);detail.put("evaluatorVersion",evaluationEngine.registry().stream().filter(e->e.code().equals(evaluatorCode)).map(EvaluationEngine.EvaluatorDescriptor::version).findFirst().orElse("NOT_REGISTERED"));detail.put("rawScore",advanced.rawScore());detail.put("status",advanced.status().name());detail.put("reason",advanced.reason());detail.put("expectedValue",advanced.expectedValue());detail.put("actualValue",advanced.actualValue());detail.put("durationMs",advanced.durationMs());detail.put("modelProvider",advanced.modelProvider());detail.put("modelId",advanced.modelId());detail.put("promptTokens",advanced.promptTokens());detail.put("completionTokens",advanced.completionTokens());}
            dimensionDiagnostics.add(detail);
        }
        String mode=String.valueOf(policy.get("aggregationMode"));Double threshold=policy.get("overallPassThreshold") instanceof Number n?n.doubleValue():null;
        EvaluationPolicyAggregator.Result result=new EvaluationPolicyAggregator().aggregate(mode,String.valueOf(policy.get("missingMetricPolicy")),threshold,values);
        boolean requiredScorerError=dimensions.stream().filter(item->item instanceof Map<?,?> map&&Boolean.TRUE.equals(map.get("enabled"))&&Boolean.TRUE.equals(map.get("required"))).map(item->advancedDimensions.stream().filter(d->d.dimensionCode().equals(String.valueOf(((Map<?,?>)item).get("dimension_code")))).findFirst().orElse(null)).anyMatch(d->d!=null&&d.status()==ScoreStatus.ERROR);
        boolean scorerCancelled=advancedDimensions.stream().anyMatch(d->d.status()==ScoreStatus.SKIPPED&&"TASK_CANCELLED".equals(d.reason()));
        String finalStatus=scorerCancelled?"SKIPPED":requiredScorerError?"ERROR":score.status()==ScoreStatus.ERROR?"ERROR":score.status()==ScoreStatus.SKIPPED?"SKIPPED":result.status();
        List<String> dimensionConflicts=dimensionConflicts(dimensionDiagnostics);
        boolean hardGateFailed=result.reasons().stream().anyMatch(reason->reason.endsWith(":HARD_GATE_FAILED"));
        if(!dimensionConflicts.isEmpty()&&!hardGateFailed&&!List.of("ERROR","SKIPPED").contains(finalStatus))finalStatus="REVIEW_REQUIRED";
        String reviewPolicy=String.valueOf(policy.get("reviewPolicy"));if("REVIEW_REQUIRED".equals(finalStatus)&&"AUTO_FAIL".equals(reviewPolicy))finalStatus="FAIL";
        List<String> decisionReasons=new ArrayList<>(result.reasons());if(!dimensionConflicts.isEmpty())decisionReasons.addAll(dimensionConflicts);
        String decisionCode=!dimensionConflicts.isEmpty()&&!hardGateFailed?"DIMENSION_CONFLICT_REVIEW_REQUIRED":("REVIEW_REQUIRED".equals(finalStatus)&&"AUTO_FAIL".equals(reviewPolicy)?"REVIEW_POLICY_AUTO_FAIL":result.decisionCode());
        Map<String,Object> output=new LinkedHashMap<>();output.put("status",finalStatus);output.put("normalizedScore",result.normalizedScore());output.put("weightedNumerator",result.weightedNumerator());output.put("weightDenominator",result.weightDenominator());output.put("decisionCode",decisionCode);output.put("reasons",List.copyOf(decisionReasons));output.put("dimensionConflicts",List.copyOf(dimensionConflicts));output.put("dimensions",dimensionDiagnostics);output.put("ruleCodes",includedRules.stream().distinct().toList());output.put("scoringDiagnostics",scoringDiagnostics(advancedDimensions));return java.util.Collections.unmodifiableMap(output);
    }

    private List<String> dimensionConflicts(List<Map<String,Object>> dimensions){
        Map<String,Map<String,Object>> byCode=new HashMap<>();for(Map<String,Object> dimension:dimensions)byCode.put(String.valueOf(dimension.get("dimensionCode")),dimension);
        List<String> conflicts=new ArrayList<>();Map<String,Object> correctness=byCode.get("ANSWER_CORRECTNESS"),faithfulness=byCode.get("FAITHFULNESS");
        if(isConclusive(correctness)&&isConclusive(faithfulness)&&!java.util.Objects.equals(correctness.get("status"),faithfulness.get("status")))conflicts.add("ANSWER_CORRECTNESS_FAITHFULNESS_DISAGREE");
        Map<String,Object> similarity=byCode.get("SEMANTIC_SIMILARITY");
        if(correctness!=null&&"FAIL".equals(correctness.get("status"))&&similarity!=null&&similarity.get("normalizedScore") instanceof Number score&&similarity.get("configuredThreshold") instanceof Number threshold&&score.doubleValue()>=threshold.doubleValue())conflicts.add("HIGH_REFERENCE_SIMILARITY_WITH_CORRECTNESS_FAILURE");
        return List.copyOf(conflicts);
    }
    private boolean isConclusive(Map<String,Object> dimension){return dimension!=null&&List.of("PASS","FAIL").contains(dimension.get("status"))&&Boolean.TRUE.equals(dimension.get("applicable"));}

    private Map<String,Object> scoringDiagnostics(List<EvaluationEngine.DimensionObservation> dimensions){
        Map<String,EvaluationEngine.DimensionObservation> judgeCalls=new LinkedHashMap<>();int embeddingCalls=0;long scoringMs=0;
        for(EvaluationEngine.DimensionObservation d:dimensions){Object actual=d.actualValue();if(actual instanceof Map<?,?> values){Object id=values.get("scoringCallId");if(id!=null)judgeCalls.putIfAbsent(String.valueOf(id),d);Object count=values.get("scoringCallCount");if(count instanceof Number n){embeddingCalls+=n.intValue();if(d.durationMs()!=null)scoringMs+=d.durationMs();}}}
        long prompt=0,completion=0,judgeMs=0;boolean hasPrompt=false,hasCompletion=false;
        Long reasoning=0L,total=0L;boolean hasReasoning=false,hasTotal=false;
        for(EvaluationEngine.DimensionObservation d:judgeCalls.values()){if(d.promptTokens()!=null){prompt+=d.promptTokens();hasPrompt=true;}if(d.completionTokens()!=null){completion+=d.completionTokens();hasCompletion=true;}if(d.durationMs()!=null)judgeMs+=d.durationMs();if(d.actualValue() instanceof Map<?,?> actual){if(actual.get("reasoningTokens") instanceof Number n){reasoning+=n.longValue();hasReasoning=true;}if(actual.get("totalTokens") instanceof Number n){total+=n.longValue();hasTotal=true;}}}
        Map<String,Object> out=new LinkedHashMap<>();out.put("judgeCallCount",judgeCalls.size());out.put("embeddingRequestCount",embeddingCalls);out.put("judgeDurationMs",judgeMs);out.put("embeddingDurationMs",scoringMs);out.put("promptTokens",hasPrompt?prompt:null);out.put("completionTokens",hasCompletion?completion:null);out.put("reasoningTokens",hasReasoning?reasoning:null);out.put("totalTokens",hasTotal?total:null);out.put("judgePromptVersion",judgeCalls.isEmpty()?null:EvaluationLlmJudgeEvaluator.PROMPT_VERSION);return java.util.Collections.unmodifiableMap(out);
    }
    private List<String> configuredDimensions(TaskSnapshot task){Object raw=task.runtimeSnapshot().get("evaluationPolicy");if(!(raw instanceof Map<?,?> policy))return null;Object dimensions=policy.get("dimensions");if(!(dimensions instanceof List<?> list))return null;return list.stream().filter(item->item instanceof Map<?,?> map&&Boolean.TRUE.equals(map.get("enabled"))&&"RULE_BASED".equals(String.valueOf(map.get("evaluator_code")))).map(item->String.valueOf(((Map<?,?>)item).get("dimension_code"))).toList();}
    private Map<String,Object> traceDiagnostics(List<Map<String,Object>> events,String category){List<Map<String,Object>> selected=new ArrayList<>();for(Map<String,Object> event:events){String step=String.valueOf(event.getOrDefault("step",""));boolean match="model".equals(category)?step.endsWith("model_call")||step.contains("model_selected")||step.contains("model_resolution"):step.startsWith("evidence_")||step.contains("evidence_review");if(!match)continue;Map<String,Object> safe=new LinkedHashMap<>();for(String key:List.of("step","requestedPurpose","selectedPurpose","provider","modelId","fallbackUsed","status","coverageStatus","validationStatus","protocolErrorCount","modelSuggestion","validatedCoverage","reviewOutcome","durationMs","callCount"))if(event.containsKey(key))safe.put(key,event.get(key));if(!safe.isEmpty())selected.add(safe);}return Map.of("events",List.copyOf(selected));}
    private String rewrittenQuestion(List<Map<String,Object>> events){for(Map<String,Object> event:events){if("query_rewritten".equals(event.get("step"))&&event.get("rewrittenQuestion") instanceof String value)return value;}return null;}
    private List<Map<String,Object>> priorTurnContext(String taskId,String caseResultId,int beforeTurnIndex){return jdbc.query("SELECT r.turn_index,ts.snapshot_json,r.actual_answer,r.actual_route,r.actual_answer_behavior FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id WHERE r.task_id=? AND r.case_result_id=? AND r.turn_index<? AND r.execution_status='SUCCESS' ORDER BY r.turn_index",(rs,row)->{TurnSnapshot prior=read(rs.getString("snapshot_json"),TurnSnapshot.class);Map<String,Object> turn=new LinkedHashMap<>();turn.put("turnIndex",rs.getInt("turn_index"));turn.put("question",prior.question());turn.put("actualAnswer",rs.getString("actual_answer"));turn.put("actualRoute",rs.getString("actual_route"));turn.put("actualBehavior",rs.getString("actual_answer_behavior"));return java.util.Collections.unmodifiableMap(turn);},taskId,caseResultId,beforeTurnIndex);}
    private double number(Object value,double fallback){return value instanceof Number n?n.doubleValue():fallback;}
    private Map<String,Object> traceWithAggregation(List<Map<String,Object>> trace,Map<String,Object> aggregation){Map<String,Object> output=new LinkedHashMap<>();output.put("events",List.copyOf(trace));if(aggregation!=null)output.put("evaluationAggregation",aggregation);return java.util.Collections.unmodifiableMap(output);}

    private void saveExecutionError(String taskId,String caseResultId,TurnSnapshot turn,RuntimeException exception) {
        Timestamp started=now(); String code=exception instanceof EvaluationExecutionException evaluation?evaluation.errorCode():exception instanceof ChatCompletionException?"MODEL_FAILURE":exception instanceof AccessDeniedException?"PERMISSION_REVOKED":"EXECUTION_FAILURE";
        jdbc.update("INSERT INTO rag_evaluation_turn_results (turn_result_id,task_id,case_result_id,turn_snapshot_id,turn_index,execution_status,scoring_status,scoring_details_json,trace_summary_json,error_code,error_message,started_at,finished_at) SELECT ?,?,?,turn_snapshot_id,?,'ERROR','ERROR','[]','{}',?,?,?,? FROM rag_evaluation_turn_snapshots WHERE task_id=? AND original_turn_id=? ON DUPLICATE KEY UPDATE execution_status='ERROR',scoring_status='ERROR',error_code=VALUES(error_code),error_message=VALUES(error_message),finished_at=VALUES(finished_at)",
                UUID.randomUUID().toString(),taskId,caseResultId,turn.turnIndex(),code,safeError(exception),started,now(),taskId,turn.originalTurnId());
        updateProgress(taskId);
    }

    private void saveSkipped(String taskId,String caseResultId,TurnSnapshot turn,String status,String message) {
        String scoring="CANCELLED".equals(status)?"SKIPPED":"SKIPPED";
        jdbc.update("INSERT INTO rag_evaluation_turn_results (turn_result_id,task_id,case_result_id,turn_snapshot_id,turn_index,execution_status,scoring_status,scoring_details_json,trace_summary_json,error_code,error_message,started_at,finished_at) SELECT ?,?,?,turn_snapshot_id,?,?,?,'[]','{}',?,?,?,? FROM rag_evaluation_turn_snapshots WHERE task_id=? AND original_turn_id=? ON DUPLICATE KEY UPDATE execution_status=VALUES(execution_status),scoring_status=VALUES(scoring_status),error_code=VALUES(error_code),error_message=VALUES(error_message),finished_at=VALUES(finished_at)",
                UUID.randomUUID().toString(),taskId,caseResultId,turn.turnIndex(),status,scoring,status,"CANCELLED".equals(status)?"TASK_CANCELLED":"PRECEDING_TURN_FAILED",message,now(),now(),taskId,turn.originalTurnId());
        updateProgress(taskId);
    }

    private boolean turnResultExists(String taskId,String turnId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results r JOIN rag_evaluation_turn_snapshots s ON s.turn_snapshot_id=r.turn_snapshot_id WHERE r.task_id=? AND s.original_turn_id=?",Long.class,taskId,turnId)>0;
    }

    private List<String> scopeDocuments(long userId,TaskSnapshot task) {
        if("UNRESTRICTED".equals(task.datasetScopeMode()))return null;
        if("NOT_REQUIRED".equals(task.datasetScopeMode()))return List.of();
        Set<String> allowedBases=new LinkedHashSet<>(access.readableBaseIds(userId));
        allowedBases.retainAll(task.knowledgeBaseIds());
        if(allowedBases.isEmpty())throw new AccessDeniedException();
        List<String> readable=access.readableDocumentIds(userId);
        Set<String> readableSet=new LinkedHashSet<>(readable);
        return readable.stream().filter(readableSet::contains).filter(id->documents.findDocument(id)
                .map(document->allowedBases.contains(document.knowledgeBaseId())).orElse(false)).toList();
    }

    private void revalidateSnapshotPermissions(long userId,TaskSnapshot snapshot) {
        activeUser(userId);
        if("SPECIFIC".equals(snapshot.datasetScopeMode())) {
            Set<String> readable=new LinkedHashSet<>(access.readableBaseIds(userId));
            if(snapshot.knowledgeBaseIds().stream().noneMatch(readable::contains))throw new AccessDeniedException();
        }
        for(CaseSnapshot item:snapshot.cases())for(TurnSnapshot turn:item.turns())for(ExpectedSourceView source:turn.expectedSources()) {
            access.requireReadDocument(userId,source.documentId());
            if(!source.available())throw new AccessDeniedException();
        }
    }

    private List<Map<String,Object>> sourceMaps(List<ChunkSearchHit> hits,String stage) {
        List<Map<String,Object>> result=new ArrayList<>();int rank=0;
        for(ChunkSearchHit hit:hits) {
            Map<String,Object> source=new LinkedHashMap<>();source.put("documentId",hit.documentId());
            if(hit.ingestionId()!=null)source.put("ingestionId",hit.ingestionId());
            if(hit.fileName()!=null)source.put("fileName",hit.fileName());source.put("chunkIndex",hit.chunkIndex());
            source.put("stage",stage);source.put("rank",++rank);source.put("score",hit.score());
            result.add(source);
        }
        return List.copyOf(result);
    }

    private EvaluationEngine.EvaluationEvidenceReader evaluationEvidenceReader(long userId){
        if(evaluationChunkSearch==null)return null;
        return (documentId,ingestionId,chunkIndex)->{
            try {
                access.requireReadDocument(userId,documentId);
                if(documents.findDocument(documentId).isEmpty()||!ingestionAvailable(documentId,ingestionId))return java.util.Optional.empty();
                return evaluationChunkSearch.findExactChunk(documentId,ingestionId,chunkIndex).map(ChunkSearchHit::content);
            } catch(RuntimeException deniedOrUnavailable) {
                return java.util.Optional.empty();
            }
        };
    }

    private boolean ingestionAvailable(String documentId,String ingestionId){
        if(ingestionId==null||ingestionId.isBlank())return false;
        long count=documents.countIngestions(documentId);int pageSize=100;
        for(int page=0;(long)page*pageSize<count;page++)if(documents.findIngestions(documentId,page,pageSize).stream()
                .anyMatch(i->ingestionId.equals(i.ingestionId())&&"COMPLETED".equalsIgnoreCase(i.status())))return true;
        return false;
    }

    private List<SourceMatch> matchSources(List<ExpectedSourceView> expected,List<Map<String,Object>> retrieved,
            List<Map<String,Object>> context,List<Map<String,Object>> cited) {
        List<SourceMatch> matches=new ArrayList<>();
        for(ExpectedSourceView wanted:expected) for(Map.Entry<String,List<Map<String,Object>>> stage:Map.of(
                "RETRIEVED",retrieved,"CONTEXT",context,"CITED",cited).entrySet()) {
            Map<String,Object> found=stage.getValue().stream().filter(actual->sameSource(wanted,actual)).findFirst().orElse(null);
            matches.add(new SourceMatch(wanted.documentId(),wanted.ingestionId(),wanted.chunkIndex(),stage.getKey(),
                    found!=null,found==null?"EXPECTED_SOURCE_NOT_FOUND":"STABLE_SOURCE_ID_MATCH",
                    found==null?null:integer(found.get("rank"))));
        }
        return matches;
    }

    private boolean sameSource(ExpectedSourceView expected,Map<String,Object> actual) {
        return sameSource(expected,actual,true);
    }
    private boolean sameSource(ExpectedSourceView expected,Map<String,Object> actual,boolean includeChunk) {
        if(!expected.documentId().equals(String.valueOf(actual.get("documentId"))))return false;
        if(expected.versionPolicy()==VersionPolicy.FIXED&&!java.util.Objects.equals(expected.ingestionId(),actual.get("ingestionId")))return false;
        return !includeChunk||expected.chunkIndex()==null||expected.chunkIndex().equals(integer(actual.get("chunkIndex")));
    }

    private Map<String,Object> safeEvent(Map<String,Object> event) {
        Map<String,Object> result=new LinkedHashMap<>();
        for(String key:List.of("step","requestId","route","provisionalRoute","mode","evidenceMode","evidenceStatus",
                "documentEvidenceRequired","purpose","requestedPurpose","actualPurpose","modelPurpose",
                "actualModelPurpose","routingModelPurpose","provider","modelId","fallbackUsed","fallbackReason","durationMs",
                "elapsedMs","turnCount","totalTurns","candidateCount","sourceCount","selectedCount","callCount",
                "answerLength","reason","status","path","channel","executionStatus","finishReason","truncated",
                "promptTokens","completionTokens","reasoningTokens","totalTokens","responseCharacters","budgetTokens",
                "firstTokenMs","requestStartedAt","httpStatus","outcome","timeoutType","answerPromptVersion",
                "routingPromptVersion","evidenceReviewPromptVersion","promptVersion","protocolVersion",
                "routingProtocolVersion","requestedMaxTokens","calculatedOutputTokens","callNumber","failureCode",
                "jsonParseStatus","structureValidationStatus","coverageStatus","finalEvidenceStatus",
                "evidenceAssessmentDurationMs","totalDurationMs")) {
            Object value=event.get(key);if(value!=null&&(value instanceof String||value instanceof Number||value instanceof Boolean))result.put(key,value);
        }
        for(String key:List.of("evaluationRetrievalChannels","evaluationNormalRrfSources","evaluationReviewSupplemental","evaluationVectorFallback"))
            if(event.get(key)!=null)result.put(key,event.get(key));
        return result;
    }

    private Map<String,Object> mapSource(Object raw,String stage,int rank) {
        if(!(raw instanceof Map<?,?> map))return null;
        Object doc=map.get("documentId");if(doc==null)return null;
        Map<String,Object> result=new LinkedHashMap<>();result.put("documentId",String.valueOf(doc));
        if(map.get("ingestionId")!=null)result.put("ingestionId",String.valueOf(map.get("ingestionId")));
        if(map.get("fileName")!=null)result.put("fileName",String.valueOf(map.get("fileName")));
        Object chunk=map.get("chunkIndex");if(chunk instanceof Number)result.put("chunkIndex",((Number)chunk).intValue());
        result.put("stage",stage);result.put("rank",rank);
        if(map.get("score") instanceof Number)result.put("score",map.get("score"));
        return result;
    }

    private void updateProgress(String taskId) {
        jdbc.update("UPDATE rag_evaluation_tasks SET completed_cases=(SELECT COUNT(*) FROM rag_evaluation_case_results WHERE task_id=? AND status IN ('COMPLETED','ERROR','CANCELLED','SKIPPED')),completed_turns=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=?),passed_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND scoring_status='PASS'),failed_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND scoring_status='FAIL'),review_required_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND scoring_status='REVIEW_REQUIRED'),error_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND scoring_status='ERROR'),cancelled_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND execution_status='CANCELLED'),skipped_count=(SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE task_id=? AND execution_status='SKIPPED'),updated_at=?,version=version+1 WHERE task_id=?",
                taskId,taskId,taskId,taskId,taskId,taskId,taskId,taskId,now(),taskId);
    }

    private void fillTaskTurns(String taskId,String executionStatus,String code,String message) {
        Timestamp timestamp=now();
        jdbc.update("INSERT IGNORE INTO rag_evaluation_turn_results (turn_result_id,task_id,case_result_id,turn_snapshot_id,turn_index,execution_status,scoring_status,scoring_details_json,trace_summary_json,error_code,error_message,started_at,finished_at) "
                + "SELECT UUID(),ts.task_id,cr.case_result_id,ts.turn_snapshot_id,ts.turn_index,?,'SKIPPED',JSON_ARRAY(),JSON_OBJECT(),?,?,?,? "
                + "FROM rag_evaluation_turn_snapshots ts JOIN rag_evaluation_case_results cr ON cr.case_snapshot_id=ts.case_snapshot_id "
                + "WHERE ts.task_id=? AND NOT EXISTS (SELECT 1 FROM rag_evaluation_turn_results tr WHERE tr.task_id=ts.task_id AND tr.turn_snapshot_id=ts.turn_snapshot_id)",
                executionStatus,code,message,timestamp,timestamp,taskId);
        updateProgress(taskId);
    }

    private void fillUnstartedTurns(String executionStatus,String code,String message,Timestamp timestamp) {
        List<String> staleTasks=jdbc.queryForList("SELECT task_id FROM rag_evaluation_tasks WHERE owner_node<>? AND status='FAILED' AND failure_reason=?",String.class,nodeId,
                "Task owner heartbeat expired; completed turn results were retained");
        for(String taskId:staleTasks) {
            jdbc.update("INSERT IGNORE INTO rag_evaluation_turn_results (turn_result_id,task_id,case_result_id,turn_snapshot_id,turn_index,execution_status,scoring_status,scoring_details_json,trace_summary_json,error_code,error_message,started_at,finished_at) "
                    + "SELECT UUID(),ts.task_id,cr.case_result_id,ts.turn_snapshot_id,ts.turn_index,?,'ERROR',JSON_ARRAY(),JSON_OBJECT(),?,?,?,? "
                    + "FROM rag_evaluation_turn_snapshots ts JOIN rag_evaluation_case_results cr ON cr.case_snapshot_id=ts.case_snapshot_id "
                    + "WHERE ts.task_id=? AND NOT EXISTS (SELECT 1 FROM rag_evaluation_turn_results tr WHERE tr.task_id=ts.task_id AND tr.turn_snapshot_id=ts.turn_snapshot_id)",
                    executionStatus,code,message,timestamp,timestamp,taskId);
            updateProgress(taskId);
        }
    }

    private String caseResultId(String taskId,String originalCaseId) {
        return jdbc.queryForObject("SELECT case_result_id FROM rag_evaluation_case_results cr JOIN rag_evaluation_case_snapshots cs ON cs.case_snapshot_id=cr.case_snapshot_id WHERE cr.task_id=? AND cs.original_case_id=?",String.class,taskId,originalCaseId);
    }
    private String caseScoringStatus(String taskId,String caseResultId) {
        Long errors=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE case_result_id=? AND scoring_status='ERROR'",Long.class,caseResultId);
        if(errors!=null&&errors>0)return "ERROR";
        Long fails=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE case_result_id=? AND scoring_status='FAIL'",Long.class,caseResultId);
        if(fails!=null&&fails>0)return "FAIL";
        Long review=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE case_result_id=? AND scoring_status='REVIEW_REQUIRED'",Long.class,caseResultId);
        if(review!=null&&review>0)return "REVIEW_REQUIRED";
        Long passed=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE case_result_id=? AND scoring_status='PASS'",Long.class,caseResultId);
        if(passed!=null&&passed>0)return "PASS";
        Long cancelled=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_turn_results WHERE case_result_id=? AND execution_status='CANCELLED'",Long.class,caseResultId);
        return cancelled!=null&&cancelled>0?"CANCELLED":"SKIPPED";
    }

    private Map<String,Long> failureReasons(String taskId) {
        Map<String,Long> result=new LinkedHashMap<>();
        jdbc.query("SELECT COALESCE(error_code,'UNKNOWN') code,COUNT(*) count_value FROM rag_evaluation_turn_results WHERE task_id=? AND execution_status='ERROR' GROUP BY error_code ORDER BY count_value DESC",
                (rs,n)->result.put(rs.getString("code"),rs.getLong("count_value")),taskId);
        return result;
    }

    private Metric ruleRate(List<ResultData> rows,String code) {return ruleRate(rows,code,false);}
    private Metric ruleRate(List<ResultData> rows,String code,boolean violated) {
        long denominator=0,numerator=0;
        for(ResultData row:rows)for(RuleResult rule:readRuleList(row.scoringDetails))if(code.equals(rule.ruleCode())) {
            denominator++;if(violated?rule.result()==ScoreStatus.FAIL:rule.result()==ScoreStatus.PASS)numerator++;
        }
        return ratio(numerator,denominator);
    }
    private Metric behaviorMetric(List<ResultData> rows,boolean correctRefusal) {
        long n=0,d=0;for(ResultData row:rows){TurnSnapshot turn=read(row.turnSnapshot,TurnSnapshot.class);
            if(!"SUCCESS".equals(row.executionStatus))continue;
            if(correctRefusal&&"REFUSE".equals(turn.expectedAnswerBehavior())){d++;if("REFUSE".equals(row.behavior))n++;}
            else if(!correctRefusal&&turn.expectedAnswerBehavior()!=null&&!"REFUSE".equals(turn.expectedAnswerBehavior())){d++;if("REFUSE".equals(row.behavior))n++;}}
        return ratio(n,d);
    }
    private Metric sourceRecall(List<ResultData> rows,String stage) {
        long matching=0,total=0;
        for(ResultData row:rows){TurnSnapshot turn=read(row.turnSnapshot,TurnSnapshot.class);if(turn.expectedSources().isEmpty())continue;
            String raw="RETRIEVED".equals(stage)?row.retrieved:"CONTEXT".equals(stage)?row.context:row.cited;
            List<Map<String,Object>> actual=readMapList(raw);
            for(ExpectedSourceView source:turn.expectedSources()){total++;if(actual.stream().anyMatch(item->sameSource(source,item)))matching++;}
        }
        return ratio(matching,total);
    }
    private Metric recallAt(List<ResultData> rows,int k,boolean documentLevel) {
        double total=0;long n=0;
        for(ResultData row:rows){
            TurnSnapshot turn=read(row.turnSnapshot,TurnSnapshot.class);
            if(turn.expectedSources().isEmpty())continue;
            List<Map<String,Object>> actual=rankedSources(readMapList(row.retrieved),documentLevel);
            int hit=0;
            for(ExpectedSourceView source:turn.expectedSources())
                if(actual.stream().anyMatch(item->integer(item.get("rank"))<=k&&sameSource(source,item,!documentLevel)))hit++;
            total+=(double)hit/turn.expectedSources().size();n++;
        }
        return n==0?na():new Metric(100*total/n,total,n,"OK");
    }
    private Metric mrr(List<ResultData> rows,boolean documentLevel) {
        double sum=0;long n=0;
        for(ResultData row:rows){
            TurnSnapshot turn=read(row.turnSnapshot,TurnSnapshot.class);
            if(turn.expectedSources().isEmpty())continue;
            int rank=rankedSources(readMapList(row.retrieved),documentLevel).stream()
                    .filter(item->turn.expectedSources().stream().anyMatch(source->sameSource(source,item,!documentLevel)))
                    .map(item->integer(item.get("rank"))).filter(java.util.Objects::nonNull)
                    .min(Integer::compareTo).orElse(0);
            sum+=rank==0?0:1.0/rank;n++;
        }
        return n==0?na():new Metric(sum/n,sum,n,"OK");
    }
    private List<Map<String,Object>> rankedSources(List<Map<String,Object>> sources,boolean documentLevel) {
        List<Map<String,Object>> ordered=sources.stream().filter(item->integer(item.get("rank"))!=null)
                .sorted(Comparator.comparingInt(item->integer(item.get("rank")))).toList();
        if(!documentLevel)return ordered;
        Set<String> seen=new LinkedHashSet<>();List<Map<String,Object>> documents=new ArrayList<>();int rank=0;
        for(Map<String,Object> source:ordered){
            String id=String.valueOf(source.get("documentId"));
            if(seen.add(id)){Map<String,Object> document=new HashMap<>(source);document.put("rank",++rank);documents.add(document);}
        }
        return documents;
    }
    private Metric percentile(List<ResultData> rows,int p){List<Long> values=rows.stream().map(ResultData::duration).filter(java.util.Objects::nonNull).sorted().toList();if(values.isEmpty())return na();int index=(int)Math.ceil(p/100.0*values.size())-1;return metric(values.get(Math.max(0,index)),values.size());}
    private Metric max(List<ResultData> rows){List<Long> values=rows.stream().map(ResultData::duration).filter(java.util.Objects::nonNull).toList();return values.isEmpty()?na():metric(values.stream().max(Long::compareTo).orElseThrow(),values.size());}
    private Metric mean(List<Long> values){return values.isEmpty()?na():new Metric(values.stream().mapToLong(Long::longValue).average().orElseThrow(),values.stream().mapToLong(Long::longValue).sum(),values.size(),"OK");}
    private Metric ratio(long numerator,long denominator){return denominator==0?na():new Metric(100.0*numerator/denominator,numerator,denominator,"OK");}
    private Metric metric(long value,long samples){return new Metric((double)value,value,samples,"OK");}
    private Metric na(){return new Metric(null,0,0,"NOT_APPLICABLE");}
    private Long sumNullable(List<Long> values){return values.stream().anyMatch(java.util.Objects::nonNull)?values.stream().filter(java.util.Objects::nonNull).mapToLong(Long::longValue).sum():null;}

    private TaskView mapTaskRow(ResultSet rs,int row) throws java.sql.SQLException {
        return new TaskView(rs.getString("task_id"),rs.getString("task_name"),rs.getString("description"),rs.getString("dataset_id"),rs.getString("dataset_name_snapshot"),rs.getLong("dataset_revision"),rs.getString("institution_id"),rs.getLong("created_by"),TaskStatus.valueOf(rs.getString("status")),rs.getString("question_mode"),EvidenceProcessingMode.valueOf(rs.getString("evidence_mode")),ScoringMode.valueOf(rs.getString("scoring_mode")),rs.getString("evaluation_policy_id"),nullableLong(rs,"evaluation_policy_revision"),rs.getInt("concurrency"),rs.getInt("total_cases"),rs.getInt("total_turns"),rs.getInt("total_scored_turns"),rs.getInt("completed_cases"),rs.getInt("completed_turns"),rs.getInt("passed_count"),rs.getInt("failed_count"),rs.getInt("review_required_count"),rs.getInt("error_count"),rs.getInt("cancelled_count"),rs.getInt("skipped_count"),instant(rs,"started_at"),instant(rs,"finished_at"),instant(rs,"created_at"),instant(rs,"updated_at"),rs.getString("failure_reason"));
    }
    private Map<String,Object> taskRow(long userId,String taskId){
        AuthUser user=activeUser(userId);
        List<Map<String,Object>> rows=jdbc.query("SELECT * FROM rag_evaluation_tasks WHERE task_id=?",
                (org.springframework.jdbc.core.RowMapper<Map<String,Object>>)(rs,n)->{Map<String,Object> row=new HashMap<>();var md=rs.getMetaData();for(int i=1;i<=md.getColumnCount();i++)row.put(md.getColumnLabel(i),rs.getObject(i));return row;},taskId);
        if(rows.isEmpty())throw new IllegalArgumentException("Evaluation task was not found");
        Map<String,Object> row=rows.get(0);
        if(!user.isAdmin()&&!java.util.Objects.equals(row.get("institution_id"),user.departmentId()))throw new AccessDeniedException();
        return row;
    }
    private TaskView mapTask(Map<String,Object> row){
        return new TaskView(String.valueOf(row.get("task_id")),String.valueOf(row.get("task_name")),String.valueOf(row.get("description")),String.valueOf(row.get("dataset_id")),String.valueOf(row.get("dataset_name_snapshot")),((Number)row.get("dataset_revision")).longValue(),row.get("institution_id")==null?null:String.valueOf(row.get("institution_id")),((Number)row.get("created_by")).longValue(),TaskStatus.valueOf(String.valueOf(row.get("status"))),String.valueOf(row.get("question_mode")),EvidenceProcessingMode.valueOf(String.valueOf(row.get("evidence_mode"))),ScoringMode.valueOf(String.valueOf(row.get("scoring_mode"))),row.get("evaluation_policy_id")==null?null:String.valueOf(row.get("evaluation_policy_id")),row.get("evaluation_policy_revision")==null?null:((Number)row.get("evaluation_policy_revision")).longValue(),((Number)row.get("concurrency")).intValue(),((Number)row.get("total_cases")).intValue(),((Number)row.get("total_turns")).intValue(),((Number)row.get("total_scored_turns")).intValue(),((Number)row.get("completed_cases")).intValue(),((Number)row.get("completed_turns")).intValue(),((Number)row.get("passed_count")).intValue(),((Number)row.get("failed_count")).intValue(),((Number)row.get("review_required_count")).intValue(),((Number)row.get("error_count")).intValue(),((Number)row.get("cancelled_count")).intValue(),((Number)row.get("skipped_count")).intValue(),asInstant(row.get("started_at")),asInstant(row.get("finished_at")),asInstant(row.get("created_at")),asInstant(row.get("updated_at")),row.get("failure_reason")==null?null:String.valueOf(row.get("failure_reason")));
    }
    private Instant asInstant(Object value){if(value instanceof Timestamp timestamp)return timestamp.toInstant();if(value instanceof java.util.Date date)return date.toInstant();if(value instanceof Instant instant)return instant;return null;}
    private TurnResultView mapTurnResult(ResultSet rs,int row)throws java.sql.SQLException{
        String resultId=rs.getString("turn_result_id");
        return new TurnResultView(resultId,rs.getString("case_code"),rs.getString("case_name"),rs.getInt("turn_index"),ExecutionStatus.valueOf(rs.getString("execution_status")),ScoreStatus.valueOf(rs.getString("scoring_status")),rs.getString("actual_answer"),rs.getString("actual_route"),rs.getString("actual_answer_behavior"),rs.getString("evidence_status"),readMapList(rs.getString("actual_retrieved_sources_json")),readMapList(rs.getString("actual_context_sources_json")),readMapList(rs.getString("actual_cited_sources_json")),readRuleList(rs.getString("scoring_details_json")),nullableDouble(rs,"rule_score"),nullableLong(rs,"duration_ms"),nullableLong(rs,"first_token_ms"),nullableLong(rs,"prompt_tokens"),nullableLong(rs,"completion_tokens"),nullableLong(rs,"total_tokens"),nullableInt(rs,"model_call_count"),rs.getString("error_code"),rs.getString("error_message"),instant(rs,"started_at"),instant(rs,"finished_at"),latestReview(resultId),readMap(rs.getString("trace_summary_json")),read(rs.getString("expected_snapshot_json"),TurnSnapshot.class));
    }
    private TaskSnapshot sanitizeSnapshot(long userId,TaskSnapshot source){
        List<CaseSnapshot> cases=source.cases().stream().map(c->new CaseSnapshot(c.originalCaseId(),c.caseCode(),c.name(),c.difficulty(),c.tags(),c.sortOrder(),c.turns().stream().map(t->sanitizeExpectedTurn(userId,t).turn()).toList())).toList();
        return new TaskSnapshot(source.schemaVersion(),source.datasetScopeMode(),source.knowledgeBaseIds(),source.questionMode(),source.evidenceProcessingMode(),source.scoringMode(),source.evaluatorVersion(),cases,source.runtimeSnapshot());
    }
    private SanitizedTurn sanitizeExpectedTurn(long userId,TurnSnapshot turn){
        List<ExpectedSourceView> sources=new ArrayList<>();boolean hidden=false;
        for(ExpectedSourceView source:turn.expectedSources()){
            if(canReadSource(userId,source.documentId()))sources.add(source);
            else{hidden=true;sources.add(new ExpectedSourceView(source.id(),source.documentId(),"[restricted]",source.versionPolicy(),source.ingestionId(),source.chunkIndex(),false,"ACCESS_REVOKED"));}
        }
        TurnSnapshot sanitized=new TurnSnapshot(turn.originalTurnId(),turn.turnIndex(),turn.question(),turn.evaluationEnabled(),hidden?null:turn.referenceAnswer(),turn.expectedAnswerBehavior(),turn.expectedRoute(),hidden?List.of():turn.requiredKeywords(),turn.forbiddenKeywords(),hidden?List.of():turn.referenceFacts(),turn.notes(),sources);
        return new SanitizedTurn(sanitized,hidden);
    }
    private TurnResultView sanitizeResult(long userId,TurnResultView row){
        SanitizedTurn expected=sanitizeExpectedTurn(userId,row.expectedTurn());
        boolean hidden=expected.hidden()||hasHiddenSource(userId,row.actualRetrievedSources())||hasHiddenSource(userId,row.actualContextSources())||hasHiddenSource(userId,row.actualCitedSources());
        List<Map<String,Object>> retrieved=visibleSources(userId,row.actualRetrievedSources());
        List<Map<String,Object>> context=visibleSources(userId,row.actualContextSources());
        List<Map<String,Object>> cited=visibleSources(userId,row.actualCitedSources());
        return new TurnResultView(row.turnResultId(),row.caseCode(),row.caseName(),row.turnIndex(),row.executionStatus(),row.scoringStatus(),hidden?null:row.actualAnswer(),row.actualRoute(),row.actualAnswerBehavior(),row.evidenceStatus(),retrieved,context,cited,hidden?List.of():row.scoringDetails(),row.ruleScore(),row.durationMs(),row.firstTokenMs(),row.promptTokens(),row.completionTokens(),row.totalTokens(),row.observedModelCallCount(),row.errorCode(),row.errorMessage(),row.startedAt(),row.finishedAt(),row.review(),hidden?Map.of("redacted",true,"reason","DOCUMENT_ACCESS_REVOKED"):row.traceSummary(),expected.turn());
    }
    private List<Map<String,Object>> visibleSources(long userId,List<Map<String,Object>> values){return values.stream().filter(source->canReadSource(userId,String.valueOf(source.get("documentId")))).toList();}
    private boolean hasHiddenSource(long userId,List<Map<String,Object>> values){return values.stream().anyMatch(source->!canReadSource(userId,String.valueOf(source.get("documentId"))));}
    private boolean canReadSource(long userId,String documentId){try{access.requireReadDocument(userId,documentId);return true;}catch(RuntimeException denied){return false;}}
    private record SanitizedTurn(TurnSnapshot turn,boolean hidden){}
    private ReviewRecord latestReview(String resultId){return jdbc.query("SELECT reviewer_id,outcome,notes,created_at FROM rag_evaluation_reviews WHERE turn_result_id=? ORDER BY created_at DESC,review_id DESC LIMIT 1",(rs,n)->new ReviewRecord(rs.getString("outcome"),rs.getString("notes"),rs.getLong("reviewer_id"),instant(rs,"created_at")),resultId).stream().findFirst().orElse(null);}
    private void validatePage(int page,int size){if(page<0||size<1||size>100)throw new IllegalArgumentException("page must be non-negative and size must be 1 to 100");}
    private AuthUser activeUser(long userId){AuthUser user=users.findById(userId).orElseThrow(AccessDeniedException::new);if(!user.isActive()||!"INTERNAL".equals(user.accountSource()))throw new AccessDeniedException();return user;}
    private String normalizeQuestionMode(String value){String mode=value==null||value.isBlank()?"AUTO":value.strip().toUpperCase(java.util.Locale.ROOT);if(!List.of("AUTO","CHAT","GENERAL","DOCUMENT","HYBRID","UNCERTAIN").contains(mode))throw new IllegalArgumentException("Unsupported questionMode");return mode;}
    private String required(String value,String field){if(value==null||value.isBlank())throw new IllegalArgumentException(field+" is required");return value.strip();}
    private String write(Object value){return json.writeValueAsString(value);}
    private <T>T read(String value,Class<T> type){return json.readValue(value,type);}
    private List<Map<String,Object>> readMapList(String value){if(value==null||value.isBlank())return List.of();return json.readValue(value,new TypeReference<List<Map<String,Object>>>(){});}
    private List<RuleResult> readRuleList(String value){if(value==null||value.isBlank())return List.of();return json.readValue(value,new TypeReference<List<RuleResult>>(){});}
    private Map<String,Object> readMap(String value){if(value==null||value.isBlank())return Map.of();Object parsed=json.readValue(value,Object.class);if(parsed instanceof Map<?,?> map){Map<String,Object> result=new LinkedHashMap<>();map.forEach((key,item)->result.put(String.valueOf(key),item));return java.util.Collections.unmodifiableMap(result);}if(parsed instanceof List<?> list)return Map.of("events",list);return Map.of();}
    private Timestamp now(){return Timestamp.from(Instant.now());}
    private Instant instant(ResultSet rs,String field)throws java.sql.SQLException{Timestamp value=rs.getTimestamp(field);return value==null?null:value.toInstant();}
    private Long nullableLong(ResultSet rs,String field)throws java.sql.SQLException{long value=rs.getLong(field);return rs.wasNull()?null:value;}
    private Integer nullableInt(ResultSet rs,String field)throws java.sql.SQLException{int value=rs.getInt(field);return rs.wasNull()?null:value;}
    private Double nullableDouble(ResultSet rs,String field)throws java.sql.SQLException{double value=rs.getDouble(field);return rs.wasNull()?null:value;}
    private Integer integer(Object value){return value instanceof Number n?n.intValue():null;}
    private String safeError(Throwable ex){String type=ex.getClass().getSimpleName();String message=ex.getMessage();if(message==null||message.isBlank())return type;String safe=message.replaceAll("(?i)(api[_-]?key|token|password)\\s*[:=]\\s*[^ ,;]+","$1=[REDACTED]").replaceAll("[\\r\\n]+"," ");return (type+": "+safe).substring(0,Math.min(1000,(type+": "+safe).length()));}
    private String rootType(Throwable ex){while(ex.getCause()!=null&&ex.getCause()!=ex)ex=ex.getCause();return ex.getClass().getSimpleName();}
    private record ResultData(String scoreStatus,String executionStatus,String route,String behavior,Long duration,Long firstToken,Long promptTokens,Long completionTokens,Long totalTokens,Integer modelCalls,String scoringDetails,String retrieved,String context,String cited,String traceSummary,String turnSnapshot){}
    private static final class TaskHandle {private final java.util.concurrent.atomic.AtomicBoolean cancelled=new java.util.concurrent.atomic.AtomicBoolean();private volatile Future<?> taskFuture;private volatile ExecutorService caseExecutor;private void cancel(){cancelled.set(true);if(taskFuture!=null)taskFuture.cancel(true);if(caseExecutor!=null)caseExecutor.shutdownNow();}}
    private final class TurnCapture {
        private final long started;private final StringBuilder answer=new StringBuilder();private String requestId,route,evidenceStatus;private String refusalReason;private boolean clarification,retrievalSummarySeen;private int modelCalls;private long firstTokenMs=-1;private Long promptTokens,completionTokens,totalTokens;private List<Map<String,Object>> retrievedSources=new ArrayList<>();private final List<Map<String,Object>> citedSources=new ArrayList<>(),safeTrace=new ArrayList<>();private List<Map<String,Object>> contextSources=new ArrayList<>();
        private TurnCapture(long started){this.started=started;}
        private void accept(Map<String,Object> event){Object id=event.get("requestId");if(id!=null)requestId=String.valueOf(id);Object stepValue=event.get("step");String step=stepValue==null?"":String.valueOf(stepValue);
            if(List.of("routing","history_assessing","document_selection_started","document_selection_expansion_started","evidence_assessment_call").contains(step))modelCalls++;
            if("final_answer_model_call".equals(step))modelCalls+=Math.max(1,integer(event.get("callCount"))==null?1:integer(event.get("callCount")));
            if("route_selected".equals(step)){route=string(event.get("route"));evidenceStatus=string(event.get("evidenceStatus"));}
            if("answer_withheld".equals(step))refusalReason=string(event.get("reason"));if("clarification_required".equals(step))clarification=true;
            if("retrieval_summary".equals(step)&&event.get("evaluationNormalRrfSources") instanceof List<?> normal){retrievalSummarySeen=true;List<Map<String,Object>> stable=new ArrayList<>();for(Object source:normal){Map<String,Object> m=mapSource(source,"NORMAL_RRF",stable.size()+1);if(m!=null)stable.add(m);}retrievedSources=stable;}
            if("retrieved".equals(step)&&!retrievalSummarySeen&&event.get("candidates") instanceof List<?> candidates){int rank=0;for(Object candidate:candidates){Map<String,Object> m=mapSource(candidate,"RETRIEVED",++rank);if(m!=null)retrievedSources.add(m);}}
            if("answer_context_sources".equals(step)&&event.get("sources") instanceof List<?> sources){for(Object source:sources){Map<String,Object> m=mapSource(source,"CONTEXT",contextSources.size()+1);if(m!=null)contextSources.add(m);}}
            if("answer_citation_mapping".equals(step)&&event.get("citedSources") instanceof List<?> sources){for(Object source:sources){Map<String,Object> m=mapSource(source,"CITED",citedSources.size()+1);if(m!=null)citedSources.add(m);}}
            if(promptTokens==null)promptTokens=longValue(event.get("promptTokens"));if(completionTokens==null)completionTokens=longValue(event.get("completionTokens"));if(totalTokens==null)totalTokens=longValue(event.get("totalTokens"));
            if(!step.isBlank())safeTrace.add(safeEvent(event));
        }
        private String behavior(){if(technicalFailure())return "ERROR";if(clarification)return "CLARIFY";if(refusalReason!=null)return "REFUSE";if("PARTIAL".equals(evidenceStatus))return "PARTIAL";if("NOT_REVIEWED".equals(evidenceStatus))return "UNKNOWN";return "ANSWER";}
        private boolean technicalFailure(){return List.of("EVIDENCE_REVIEW_PROTOCOL_FAILURE","DOCUMENT_RETRIEVAL_FAILURE","APPLICATION_TIMEOUT","MODEL_CALL_TIMEOUT").contains(refusalReason);}
        private Long longValue(Object value){return value instanceof Number n?n.longValue():null;}
        private String string(Object value){return value==null?null:String.valueOf(value);}
        private Integer integer(Object value){return value instanceof Number n?n.intValue():null;}
        private List<Map<String,Object>> safeTrace(){return List.copyOf(safeTrace);}
    }
}
