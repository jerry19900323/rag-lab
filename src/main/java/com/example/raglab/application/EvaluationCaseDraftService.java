package com.example.raglab.application;

import static com.example.raglab.application.EvaluationDatasetDtos.*;

import com.example.raglab.application.EvaluationTaskDtos.ExecutionStatus;
import com.example.raglab.application.EvaluationTaskDtos.ScoreStatus;
import com.example.raglab.application.EvaluationTaskDtos.TurnResultView;
import com.example.raglab.application.EvaluationTaskDtos.TurnSnapshot;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Creates reviewable evaluation cases from authorized, stable source records. */
@Service
public class EvaluationCaseDraftService {
    private final JdbcTemplate jdbc;
    private final EvaluationDatasetService datasets;
    private final ConversationHistoryService history;
    private final ChatTraceService traces;
    private final DocumentScopeService documentScopes;
    private final DocumentMetadataQuery documents;
    private final EvaluationTaskService tasks;
    private final UserAccountStore users;
    private final EvaluationCaseDraftSettings settings;
    private final ChunkSearchService chunkSearch;
    private final JsonMapper json = new JsonMapper();

    @Autowired
    public EvaluationCaseDraftService(JdbcTemplate jdbc, EvaluationDatasetService datasets,
            ConversationHistoryService history, ChatTraceService traces, DocumentScopeService documentScopes,
            DocumentMetadataQuery documents, EvaluationTaskService tasks, UserAccountStore users,
            EvaluationCaseDraftSettings settings, ChunkSearchService chunkSearch) {
        this.jdbc = jdbc; this.datasets = datasets; this.history = history; this.traces = traces;
        this.documentScopes = documentScopes; this.documents = documents; this.tasks = tasks;
        this.users = users; this.settings = settings; this.chunkSearch = chunkSearch;
    }

    public EvaluationCaseDraftService(JdbcTemplate jdbc, EvaluationDatasetService datasets,
            ConversationHistoryService history, ChatTraceService traces, DocumentScopeService documentScopes,
            DocumentMetadataQuery documents, EvaluationTaskService tasks, UserAccountStore users,
            EvaluationCaseDraftSettings settings) {
        this(jdbc, datasets, history, traces, documentScopes, documents, tasks, users, settings, null);
    }

    public Map<String, Object> validateSources(long userId, SourceValidationRequest request) {
        if (request == null || (request.datasetId() == null && request.draftId() == null))
            throw new IllegalArgumentException("datasetId or draftId is required");
        String datasetId = request.datasetId();
        Map<String, Object> savedDraft = null;
        if (request.draftId() != null) {
            savedDraft = authorizedRow(userId, request.draftId());
            String storedDataset = String.valueOf(savedDraft.get("target_dataset_id"));
            if (datasetId != null && !datasetId.equals(storedDataset))
                throw new IllegalArgumentException("Draft does not belong to the requested dataset");
            datasetId = storedDataset;
        }
        DatasetView dataset = datasets.get(userId, datasetId);
        List<SourceValidationTurn> turns = request.turns();
        if (turns == null && savedDraft != null) {
            CaseInput content = readCase(readMap(String.valueOf(savedDraft.get("content_json"))));
            turns = content.turns().stream().map(turn -> new SourceValidationTurn(turn.turnIndex(), turn.expectedSources())).toList();
        }
        if (turns == null || turns.isEmpty() || turns.size() > settings.maxTurns())
            throw new IllegalArgumentException("One to configured maximum source validation turns are required");
        List<Map<String, Object>> results = new ArrayList<>();
        int sourceCount = 0;
        for (SourceValidationTurn turn : turns) {
            if (turn == null || turn.turnIndex() == null || turn.turnIndex() < 1 || turn.sources() == null)
                throw new IllegalArgumentException("Invalid source validation turn");
            for (int i = 0; i < turn.sources().size(); i++) {
                if (++sourceCount > settings.maxBatch()) throw new IllegalArgumentException("Too many sources to validate");
                results.add(validateSource(userId, dataset, turn.turnIndex(), i, turn.sources().get(i)));
            }
        }
        return Map.of("datasetId", dataset.id(), "draftId", Objects.toString(request.draftId(), ""),
                "validatedAt", Instant.now(), "results", List.copyOf(results));
    }

    public Map<String, Object> previewSources(long userId, SourcePreviewRequest request) {
        if (request == null || request.draftId() == null || request.sources() == null
                || request.sources().isEmpty() || request.sources().size() > settings.maxBatch())
            throw new IllegalArgumentException("draftId and one to configured maximum source locators are required");
        int maxCharacters = request.maxCharacters() == null ? 4000 : request.maxCharacters();
        if (maxCharacters < 1 || maxCharacters > settings.maxSourceReferenceCharacters())
            throw new IllegalArgumentException("maxCharacters exceeds the configured source preview limit");
        Map<String, Object> row = authorizedRow(userId, request.draftId());
        CaseInput content = readCase(readMap(String.valueOf(row.get("content_json"))));
        DatasetView dataset = datasets.get(userId, String.valueOf(row.get("target_dataset_id")));
        List<Map<String, Object>> previews = new ArrayList<>();
        for (SourceLocator locator : request.sources()) {
            if (locator == null || locator.turnIndex() < 1 || locator.sourceIndex() < 0
                    || locator.turnIndex() > content.turns().size())
                throw new IllegalArgumentException("Invalid source locator");
            TurnInput turn = content.turns().get(locator.turnIndex() - 1);
            if (turn.turnIndex() != locator.turnIndex() || locator.sourceIndex() >= turn.expectedSources().size())
                throw new IllegalArgumentException("Source locator does not exist in the draft");
            ExpectedSourceInput source = turn.expectedSources().get(locator.sourceIndex());
            Map<String, Object> validation = validateSource(userId, dataset, locator.turnIndex(), locator.sourceIndex(), source);
            Map<String, Object> item = new LinkedHashMap<>(validation);
            if (!"VALID".equals(validation.get("status")) || source.chunkIndex() == null || chunkSearch == null) {
                item.put("contentAvailable", false);
                if (source.chunkIndex() == null) item.put("status", "CHUNK_REQUIRED");
                else if (chunkSearch == null && "VALID".equals(validation.get("status"))) item.put("status", "UNVERIFIABLE");
            } else {
                String ingestion = source.versionPolicy() == VersionPolicy.CURRENT
                        ? documents.findDocument(source.documentId()).map(DocumentSummary::currentIngestionId).orElse(null)
                        : source.ingestionId();
                var chunk = ingestion == null ? java.util.Optional.<ChunkSearchHit>empty()
                        : chunkSearch.findExactChunk(source.documentId(), ingestion, source.chunkIndex());
                if (chunk.isEmpty()) {
                    item.put("status", "CHUNK_NOT_FOUND"); item.put("contentAvailable", false);
                } else {
                    String raw = chunk.get().content() == null ? "" : chunk.get().content();
                    boolean truncated = raw.length() > maxCharacters;
                    item.put("content", truncated ? raw.substring(0, maxCharacters) : raw);
                    item.put("contentLength", raw.length()); item.put("truncated", truncated);
                    item.put("contentAvailable", true); item.put("fileName", chunk.get().fileName());
                    item.put("chunkIndex", chunk.get().chunkIndex());
                    item.put("startOffset", chunk.get().startOffset()); item.put("endOffset", chunk.get().endOffset());
                }
            }
            previews.add(item);
        }
        return Map.of("draftId", request.draftId(), "previewedAt", Instant.now(), "items", List.copyOf(previews));
    }

    private Map<String, Object> validateSource(long userId, DatasetView dataset, int turnIndex,
            int sourceIndex, ExpectedSourceInput source) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("turnIndex", turnIndex); result.put("sourceIndex", sourceIndex);
        if (source == null || source.documentId() == null || source.documentId().isBlank()) {
            result.put("status", "UNVERIFIABLE"); result.put("reason", "DOCUMENT_ID_REQUIRED"); return result;
        }
        if (!documentScopes.canReadDocument(userId, source.documentId())) {
            result.put("status", "NO_ACCESS"); result.put("reason", "SOURCE_UNAVAILABLE"); return result;
        }
        DocumentSummary document = documents.findDocument(source.documentId()).orElse(null);
        if (document == null) {
            result.put("status", "DOCUMENT_DELETED"); result.put("reason", "DOCUMENT_UNAVAILABLE"); return result;
        }
        if (!scopeCompatible(dataset, document)) {
            result.put("status", "SCOPE_CONFLICT"); result.put("reason", "SOURCE_OUTSIDE_DATASET_SCOPE");
            result.put("documentId", document.documentId()); return result;
        }
        VersionPolicy policy = source.versionPolicy() == null ? VersionPolicy.CURRENT : source.versionPolicy();
        String ingestion = source.ingestionId();
        if (policy == VersionPolicy.CURRENT) {
            if (ingestion != null || source.chunkIndex() != null) {
                result.put("status", "SCOPE_CONFLICT"); result.put("reason", "CURRENT_SOURCE_CANNOT_BIND_VERSION_OR_CHUNK");
                result.put("documentId", document.documentId()); return result;
            }
            ingestion = document.currentIngestionId();
        } else if (ingestion == null || ingestion.isBlank()) {
            result.put("status", "VERSION_INVALID"); result.put("reason", "FIXED_INGESTION_REQUIRED");
            result.put("documentId", document.documentId()); return result;
        }
        if (!isCompletedIngestion(document.documentId(), ingestion)) {
            result.put("status", policy == VersionPolicy.CURRENT ? "UNVERIFIABLE" : "VERSION_INVALID");
            result.put("reason", "INGESTION_UNAVAILABLE"); result.put("documentId", document.documentId());
            result.put("fileName", document.fileName()); return result;
        }
        if (source.chunkIndex() != null) {
            if (source.chunkIndex() < 0 || chunkSearch == null
                    || chunkSearch.findExactChunk(document.documentId(), ingestion, source.chunkIndex()).isEmpty()) {
                result.put("status", chunkSearch == null ? "UNVERIFIABLE" : "CHUNK_NOT_FOUND");
                result.put("reason", chunkSearch == null ? "CHUNK_LOOKUP_UNAVAILABLE" : "CHUNK_NOT_FOUND");
                result.put("documentId", document.documentId()); result.put("fileName", document.fileName()); return result;
            }
        }
        result.put("status", "VALID"); result.put("reason", "SOURCE_AVAILABLE");
        result.put("documentId", document.documentId()); result.put("ingestionId", ingestion);
        result.put("versionPolicy", policy.name()); result.put("chunkIndex", source.chunkIndex());
        result.put("fileName", document.fileName()); result.put("knowledgeBaseId", document.knowledgeBaseId());
        return result;
    }

    public Map<String,Object> historyEligibility(long userId, String conversationId) {
        List<ConversationHistoryService.Turn> turns = history.availableStableTurns(userId, conversationId);
        return Map.of("conversationIdPresent", true, "eligibleTurnCount", turns.size(),
                "maxSelectableTurns", settings.maxTurns(), "turns", turns.stream().map(t -> {
                    Map<String,Object> item = new LinkedHashMap<>(); item.put("turnId", t.turnId());
                    item.put("requestId", t.requestId()); item.put("turnIndex", t.turnIndex());
                    item.put("createdAt", t.createdAt()); item.put("status", "AVAILABLE");
                    item.put("originalQuestion", t.question()); item.put("hasOriginalAnswer", t.answer()!=null);
                    return item;
                }).toList(), "legacyTurnsUnavailable", "HISTORICAL_TURN_HAS_NO_STABLE_REQUEST_ID");
    }

    public Map<String,Object> checkDuplicate(long userId,DuplicateCheckRequest request){if(request==null||request.datasetId()==null||request.questions()==null||request.questions().isEmpty()||request.questions().size()>settings.maxTurns()||request.questions().stream().anyMatch(q->q==null||q.isBlank()))throw new IllegalArgumentException("A dataset and 1 to configured max non-empty questions are required");DatasetView dataset=datasets.get(userId,request.datasetId());String normalizedQuestionHash=questionHash(request.questions());boolean sameQuestion=hasQuestionSequence(dataset.id(),normalizedQuestionHash);boolean sameOrigin=false;if(request.originType()!=null&&request.sourceReference()!=null&&!request.sourceReference().isEmpty()){String originType=request.originType().toUpperCase(Locale.ROOT);if(!Set.of("MANUAL","IMPORT","CHAT_HISTORY","EVALUATION_RESULT","AI_GENERATED").contains(originType))throw new IllegalArgumentException("Unsupported originType");String originHash=hash(originType+"|"+dataset.id()+"|"+canonicalJson(request.sourceReference()));sameOrigin=existingDraft(dataset.id(),originHash)!=null;}return Map.of("sameOrigin",sameOrigin,"sameQuestionSequence",sameQuestion,"questionHash",normalizedQuestionHash,"normalization","NFKC_CASE_WHITESPACE_ONLY_PRESERVES_PUNCTUATION_NUMBERS_UNITS_AND_NEGATION");}

    public Map<String,Object> previewHistory(long userId, HistoryRequest request) {
        requireHistoryRequest(request);
        DatasetView dataset = datasets.get(userId, request.datasetId());
        List<OriginTurn> origin = loadHistoryTurns(userId, request);
        List<Map<String,Object>> warnings = new ArrayList<>();
        if (origin.stream().anyMatch(t -> t.trace == null))
            warnings.add(issue("TRACE_UNAVAILABLE", "Original route and answer diagnostics have expired or are unavailable"));
        if (origin.stream().anyMatch(t -> t.answer == null))
            warnings.add(issue("ANSWER_UNAVAILABLE", "A historical assistant answer is unavailable; it cannot be reconstructed"));
        List<Map<String,Object>> sourceOptions = new ArrayList<>();
        for (int i=0;i<origin.size();i++) {
            OriginTurn turn=origin.get(i); Set<Integer> cited=citedNumbers(turn.trace);
            for (HistoricalSource historical:turn.turn==null?List.<HistoricalSource>of():turn.turn.sources()) {
                ChunkSearchHit source=historical.source();
                if(source==null) { warnings.add(issue("SOURCE_IDENTITY_UNAVAILABLE", "A historical source has no stable identity")); continue; }
                DocumentSummary doc=documents.findDocument(source.documentId()).orElse(null);
                boolean permitted=doc!=null&&documentScopes.canReadDocument(userId,source.documentId());
                boolean ingestionAvailable=permitted&&isCompletedIngestion(source.documentId(),source.ingestionId());
                boolean inScope=scopeCompatible(dataset,doc);
                Map<String,Object> item=new LinkedHashMap<>();item.put("turnIndex",i+1);item.put("documentId",permitted?source.documentId():null);
                item.put("ingestionId",permitted?source.ingestionId():null);item.put("chunkIndex",permitted?source.chunkIndex():null);
                item.put("fileNameSnapshot",permitted?source.fileName():null);item.put("citationNumber",historical.number());
                item.put("sourceType",cited.contains(historical.number())?"ACTUAL_CITATION":"FINAL_CONTEXT_SOURCE");
                item.put("available",permitted&&ingestionAvailable&&inScope);
                item.put("unavailableReason",!permitted?"DOCUMENT_PERMISSION_OR_DELETION":!ingestionAvailable?"DOCUMENT_VERSION_UNAVAILABLE":!inScope?"DATASET_SCOPE_MISMATCH":null);
                item.put("defaultVersionPolicy","FIXED");sourceOptions.add(item);
                if(!Boolean.TRUE.equals(item.get("available"))) warnings.add(issue(String.valueOf(item.get("unavailableReason")),"Historical source cannot be bound to this dataset in its current state"));
            }
        }
        List<String> requestIds=request.requestIds();String originHash=hash("CHAT_HISTORY|"+dataset.id()+"|"+request.conversationId()+"|"+String.join("|",requestIds));
        boolean duplicate=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_case_drafts WHERE target_dataset_id=? AND origin_hash=?",Long.class,dataset.id(),originHash)>0;
        String duplicateQuestion=questionHash(origin.stream().map(t->t.question).toList());
        boolean sameQuestion=hasQuestionSequence(dataset.id(),duplicateQuestion);
        List<Map<String,Object>> turns=new ArrayList<>();for(int i=0;i<origin.size();i++){
            OriginTurn t=origin.get(i);Map<String,Object> item=new LinkedHashMap<>();item.put("turnIndex",i+1);item.put("requestId",t.requestId);
            item.put("turnId",t.turn==null?null:t.turn.turnId());item.put("originalQuestion",t.question);item.put("retrievalQuestion",traceValue(t.trace,"retrieval_question","retrievalQuery"));
            item.put("originalAnswer",t.answer);item.put("originalAnswerAvailable",t.answer!=null);
            item.put("actualRoute",actualRoute(t.trace));item.put("actualAnswerBehavior",actualBehavior(t));
            item.put("traceStatus",t.trace==null?"UNAVAILABLE":t.trace.status());item.put("traceAvailable",t.trace!=null);
            item.put("evaluationEnabled",request.scoredRequestIds()==null||request.scoredRequestIds().isEmpty()?i==origin.size()-1:request.scoredRequestIds().contains(t.requestId));
            turns.add(item);
        }
        return Map.of("originType","CHAT_HISTORY","dataset",Map.of("datasetId",dataset.id(),"revision",dataset.revision(),"scopeMode",dataset.scopeMode(),"knowledgeBaseIds",dataset.knowledgeBaseIds()),
                "conversationId",request.conversationId(),"turns",turns,"sourceOptions",sourceOptions,"duplicate",Map.of("sameOrigin",duplicate,"sameQuestionSequence",sameQuestion,"questionHash",duplicateQuestion),
                "warnings",warnings,"caseDefaults",Map.of("caseCode",newCaseCode(),"name",turns.get(0).get("originalQuestion")),
                "referenceAnswerPolicy","EMPTY_UNLESS_USER_EXPLICITLY_SELECTS_ORIGINAL_ANSWER_DRAFT");
    }

    @Transactional
    public Map<String,Object> createHistoryDraft(long userId, CreateHistoryDraft request) {
        if(request==null||request.caseInput()==null)throw new IllegalArgumentException("caseInput is required");
        validatePayload(request.caseInput());
        requireHistoryRequest(request.history());
        DatasetView dataset=editableDataset(userId,request.history().datasetId());
        List<OriginTurn> origin=loadHistoryTurns(userId,request.history());
        CaseInput content=caseInputWithAnswers(request.caseInput(),origin,request.useOriginalAnswersAsReference(),dataset.revision());
        if(content.turns().size()!=origin.size())throw new IllegalArgumentException("Draft turn count must match the selected source turns");
        if(content.turns().size()>settings.maxTurns())throw new IllegalArgumentException("Selected history exceeds max draft turns");
        String sourceHash=hash("CHAT_HISTORY|"+dataset.id()+"|"+request.history().conversationId()+"|"+String.join("|",request.history().requestIds()));
        String duplicate=existingDraft(dataset.id(),sourceHash);if(duplicate!=null)return draft(userId,duplicate,true);
        String textHash=questionHash(content.turns().stream().map(TurnInput::question).toList());
        String id=UUID.randomUUID().toString();Instant now=Instant.now();Map<String,Object> originRef=Map.of("conversationId",request.history().conversationId(),"requestIds",request.history().requestIds());
        Map<String,Object> sourceSnapshot=historySnapshot(userId,origin,true);
        String createdId=insertDraft(id,dataset,userId,"CHAT_HISTORY",originRef,sourceHash,content,sourceSnapshot,request.history().includeOriginalContent(),textHash,now);
        return draft(userId,createdId,!createdId.equals(id));
    }

    @Transactional public Map<String,Object> createAuthoredDraft(long userId,AuthoredDraftRequest request){if(request==null||request.caseInput()==null)throw new IllegalArgumentException("caseInput is required");String originType=request.originType()==null?"MANUAL":request.originType().toUpperCase(Locale.ROOT);if(!Set.of("MANUAL","IMPORT","AI_GENERATED").contains(originType))throw new IllegalArgumentException("originType must be MANUAL, IMPORT, or AI_GENERATED");DatasetView dataset=editableDataset(userId,request.datasetId());validatePayload(request.caseInput());Map<String,Object> sourceRef=request.sourceReference()==null?Map.of():request.sourceReference();if(write(sourceRef).length()>settings.maxSourceReferenceCharacters())throw new IllegalArgumentException("sourceReference is too large");String stableGenerationKey=originType.equals("AI_GENERATED")&&sourceRef.get("generationTaskId") instanceof String taskId&&sourceRef.get("batchIndex") instanceof Number batch&&sourceRef.get("generationOrdinal") instanceof Number ordinal?taskId+"|"+batch.intValue()+"|"+ordinal.intValue():null;String originHash=hash(originType+"|"+dataset.id()+"|"+(stableGenerationKey!=null?stableGenerationKey:sourceRef.isEmpty()?UUID.randomUUID():canonicalJson(sourceRef)));String questionHash=questionHash(request.caseInput().turns().stream().map(TurnInput::question).toList());boolean duplicateWarning=hasQuestionSequence(dataset.id(),questionHash);String id=UUID.randomUUID().toString();Instant now=Instant.now();String created=insertDraft(id,dataset,userId,originType,sourceRef,originHash,request.caseInput(),Map.of("originContentAvailable",false),false,questionHash,now);Map<String,Object> response=draft(userId,created,!created.equals(id));response.put("duplicateQuestionWarning",duplicateWarning);return response;}

    @Transactional
    public Map<String,Object> createEvaluationResultDraft(long userId, EvaluationResultRequest request) {
        if(request==null)throw new IllegalArgumentException("Request is required");DatasetView dataset=editableDataset(userId,request.datasetId());
        List<TurnResultView> rows=allResults(userId,request.taskId());TurnResultView result=rows.stream().filter(r->r.turnResultId().equals(request.turnResultId())).findFirst().orElseThrow(()->new IllegalArgumentException("Evaluation result is unavailable"));
        if(requiresSuccessfulConfirmation(result.executionStatus(),result.scoringStatus(),result.review())&&!request.includeSuccessful())throw new IllegalArgumentException("Passing evaluation results require explicit confirmation");
        List<String> contextIds=request.contextTurnResultIds()==null?List.of():request.contextTurnResultIds();
        List<TurnResultView> selected=selectEvaluationResultContext(rows,result,contextIds,settings.maxTurns());
        List<String> selectedIds=selected.stream().map(TurnResultView::turnResultId).toList();
        String originHash=hash("EVALUATION_RESULT|"+dataset.id()+"|"+request.taskId()+"|"+String.join("|",selectedIds));String existing=existingDraft(dataset.id(),originHash);if(existing!=null)return draft(userId,existing,true);
        List<TurnInput> turns=new ArrayList<>();for(int i=0;i<selected.size();i++){TurnResultView item=selected.get(i);boolean scored=i==selected.size()-1;TurnSnapshot expected=item.expectedTurn();List<ExpectedSourceInput> sources=scored?expected.expectedSources().stream().filter(ExpectedSourceView::available).map(s->new ExpectedSourceInput(s.documentId(),s.fileNameSnapshot(),s.versionPolicy(),s.ingestionId(),s.chunkIndex())).toList():List.of();turns.add(new TurnInput(i+1,expected.question(),scored,scored?expected.referenceAnswer():null,scored?enumValue(ExpectedAnswerBehavior.class,expected.expectedAnswerBehavior()):null,scored?enumValue(ChatRoute.class,expected.expectedRoute()):null,scored?expected.requiredKeywords():List.of(),scored?expected.forbiddenKeywords():List.of(),scored?expected.referenceFacts():List.of(),"Created from evaluation result "+item.turnResultId(),sources));}
        CaseInput content=new CaseInput(request.caseCode()==null?newCaseCode():request.caseCode(),request.name()==null?"Regression: "+result.caseName():request.name(),"Created from an evaluation result; review expected sources before publishing",null,List.of("regression"),true,0,turns,dataset.revision());
        Map<String,Object> originRef=Map.of("taskId",request.taskId(),"turnResultIds",selectedIds,"caseCode",result.caseCode(),"targetTurnIndex",result.turnIndex());
        Map<String,Object> sourceSnapshot=new LinkedHashMap<>();sourceSnapshot.put("turns",selected.stream().map(item->{Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("turnResultId",item.turnResultId());snapshot.put("turnIndex",item.turnIndex());snapshot.put("actualAnswer",item.actualAnswer());snapshot.put("executionStatus",item.executionStatus());snapshot.put("scoreStatus",item.scoringStatus());snapshot.put("errorCode",item.errorCode());snapshot.put("errorMessage",item.errorMessage());snapshot.put("scoringDetails",item.scoringDetails());snapshot.put("review",item.review());snapshot.put("actualSources",item.actualRetrievedSources());return snapshot;}).toList());sourceSnapshot.put("actualAnswer",result.actualAnswer());sourceSnapshot.put("executionStatus",result.executionStatus());sourceSnapshot.put("scoreStatus",result.scoringStatus());sourceSnapshot.put("errorCode",result.errorCode());sourceSnapshot.put("errorMessage",result.errorMessage());sourceSnapshot.put("scoringDetails",result.scoringDetails());sourceSnapshot.put("review",result.review());sourceSnapshot.put("actualSources",result.actualRetrievedSources());
        Instant now=Instant.now();String proposedId=UUID.randomUUID().toString();String id=insertDraft(proposedId,dataset,userId,"EVALUATION_RESULT",originRef,originHash,content,sourceSnapshot,request.shareOriginContent(),questionHash(turns.stream().map(TurnInput::question).toList()),now);
        return draft(userId,id,!id.equals(proposedId));
    }

    public PagedResult<Map<String,Object>> list(long userId,String datasetId,int page,int size,String status,String originType){
        checkPage(page,size);datasets.get(userId,datasetId);StringBuilder where=new StringBuilder("target_dataset_id=? AND expires_at>=CURRENT_TIMESTAMP(6)");List<Object> args=new ArrayList<>();args.add(datasetId);
        if(status!=null){where.append(" AND review_status=?");args.add(status);}if(originType!=null){where.append(" AND origin_type=?");args.add(originType);}
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_case_drafts WHERE "+where,Long.class,args.toArray());args.add(size);args.add((long)page*size);
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT draft_id FROM rag_evaluation_case_drafts WHERE "+where+" ORDER BY updated_at DESC,draft_id LIMIT ? OFFSET ?",args.toArray());
        List<Map<String,Object>> items=rows.stream().map(r->draft(userId,String.valueOf(r.get("draft_id")),false)).toList();return PagedResult.of(items,page,size,total==null?0:total);
    }

    /** Pages drafts from every evaluation dataset visible to the authenticated user. */
    public PagedResult<Map<String, Object>> search(long userId, DraftSearchFilter filter, int page, int size) {
        checkPage(page, size);
        AuthUser user = activeUser(userId);
        DraftSearchFilter safe = filter == null ? DraftSearchFilter.empty() : filter;
        QueryParts query = draftSearchQuery(user, safe);
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + query.fromWhere(), Long.class,
                query.parameters().toArray());
        String orderColumn = switch (safe.sort() == null ? "updatedAt" : safe.sort()) {
            case "updatedAt" -> "d.updated_at";
            case "createdAt" -> "d.created_at";
            case "status" -> "d.review_status";
            case "originType" -> "d.origin_type";
            default -> throw new IllegalArgumentException("sort must be updatedAt, createdAt, status, or originType");
        };
        String direction = safe.direction() == null ? "DESC" : safe.direction().toUpperCase(Locale.ROOT);
        if (!Set.of("ASC", "DESC").contains(direction))
            throw new IllegalArgumentException("direction must be ASC or DESC");
        List<Object> parameters = new ArrayList<>(query.parameters());
        parameters.add(size);
        parameters.add((long) page * size);
        List<Map<String, Object>> items = jdbc.query("SELECT d.draft_id,d.target_dataset_id,ds.name AS dataset_name,"
                        + "d.origin_type,d.review_status,d.revision,d.created_by,d.reviewed_by,d.reviewed_at,"
                        + "d.share_origin_content,d.published_case_id,d.created_at,d.updated_at"
                        + query.fromWhere() + " ORDER BY " + orderColumn + " " + direction
                        + ",d.target_dataset_id ASC,d.draft_id ASC LIMIT ? OFFSET ?",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("draftId", rs.getString("draft_id"));
                    item.put("datasetId", rs.getString("target_dataset_id"));
                    item.put("datasetName", rs.getString("dataset_name"));
                    item.put("originType", rs.getString("origin_type"));
                    item.put("reviewStatus", rs.getString("review_status"));
                    item.put("revision", rs.getLong("revision"));
                    item.put("createdBy", rs.getLong("created_by"));
                    long reviewerId = rs.getLong("reviewed_by");
                    item.put("reviewedBy", rs.wasNull() ? null : reviewerId);
                    Timestamp reviewedAt = rs.getTimestamp("reviewed_at");
                    item.put("reviewedAt", reviewedAt == null ? null : reviewedAt.toInstant());
                    item.put("shareOriginContent", storedShareOriginContent(rs.getObject("share_origin_content")));
                    item.put("publishedCaseId", rs.getString("published_case_id"));
                    item.put("createdAt", rs.getTimestamp("created_at").toInstant());
                    item.put("updatedAt", rs.getTimestamp("updated_at").toInstant());
                    return item;
                }, parameters.toArray());
        return PagedResult.of(items, page, size, total == null ? 0 : total);
    }

    private QueryParts draftSearchQuery(AuthUser user, DraftSearchFilter filter) {
        StringBuilder sql = new StringBuilder(" FROM rag_evaluation_case_drafts d "
                + "JOIN rag_evaluation_datasets ds ON ds.dataset_id=d.target_dataset_id "
                + "WHERE d.expires_at>=CURRENT_TIMESTAMP(6)");
        List<Object> args = new ArrayList<>();
        if (!user.isAdmin()) {
            if (user.departmentId() == null) sql.append(" AND 1=0");
            else { sql.append(" AND ds.department_id=?"); args.add(user.departmentId()); }
        }
        if (filter.datasetId() != null && filter.datasetIds() != null && !filter.datasetIds().isEmpty())
            throw new IllegalArgumentException("datasetId and datasetIds cannot be supplied together");
        List<String> datasetIds = filter.datasetIds() == null ? List.of() : filter.datasetIds();
        if (datasetIds.size() > 100 || datasetIds.stream().anyMatch(id -> id == null || id.isBlank())
                || datasetIds.stream().distinct().count() != datasetIds.size())
            throw new IllegalArgumentException("datasetIds must contain at most 100 unique non-empty identifiers");
        if (filter.datasetId() != null) {
            sql.append(" AND d.target_dataset_id=?"); args.add(filter.datasetId());
        } else if (!datasetIds.isEmpty()) {
            sql.append(" AND d.target_dataset_id IN (").append(String.join(",", java.util.Collections.nCopies(datasetIds.size(), "?"))).append(")");
            args.addAll(datasetIds);
        }
        String status = filter.status() == null || filter.status().isBlank() ? filter.reviewStatus() : filter.status();
        if (filter.status() != null && !filter.status().isBlank() && filter.reviewStatus() != null
                && !filter.status().equalsIgnoreCase(filter.reviewStatus()))
            throw new IllegalArgumentException("status and reviewStatus must match when both are supplied");
        if (status != null && !status.isBlank()) {
            status = status.toUpperCase(Locale.ROOT);
            if (!Set.of("DRAFT", "PENDING_REVIEW", "APPROVED", "REJECTED", "PUBLISHED").contains(status))
                throw new IllegalArgumentException("Unsupported draft review status");
            sql.append(" AND d.review_status=?"); args.add(status);
        }
        if (filter.originType() != null && !filter.originType().isBlank()) {
            String originType = filter.originType().toUpperCase(Locale.ROOT);
            if (!Set.of("MANUAL", "IMPORT", "CHAT_HISTORY", "EVALUATION_RESULT", "AI_GENERATED").contains(originType))
                throw new IllegalArgumentException("Unsupported draft origin type");
            sql.append(" AND d.origin_type=?"); args.add(originType);
        }
        if (filter.createdBy() != null) { sql.append(" AND d.created_by=?"); args.add(filter.createdBy()); }
        if (filter.keyword() != null && !filter.keyword().isBlank()) {
            String keyword = filter.keyword().strip().replace("!", "!!").replace("%", "!%").replace("_", "!_");
            sql.append(" AND CAST(d.content_json AS CHAR) LIKE ? ESCAPE '!' ");
            args.add("%" + keyword + "%");
        }
        appendDateRange(sql, args, "d.created_at", filter.createdFrom(), filter.createdTo(), "created");
        appendDateRange(sql, args, "d.updated_at", filter.updatedFrom(), filter.updatedTo(), "updated");
        return new QueryParts(sql.toString(), args);
    }

    private void appendDateRange(StringBuilder sql, List<Object> args, String column, Instant from, Instant to, String name) {
        if (from != null && to != null && !from.isBefore(to))
            throw new IllegalArgumentException(name + "From must be before " + name + "To");
        if (from != null) { sql.append(" AND ").append(column).append(">=?"); args.add(Timestamp.from(from)); }
        if (to != null) { sql.append(" AND ").append(column).append("<?"); args.add(Timestamp.from(to)); }
    }

    private AuthUser activeUser(long userId) {
        AuthUser user = users.findById(userId).orElseThrow(AccessDeniedException::new);
        if (!user.isActive() || !"INTERNAL".equals(user.accountSource())
                || (!user.isAdmin() && user.departmentId() == null)) throw new AccessDeniedException();
        return user;
    }

    public Map<String,Object> get(long userId,String draftId){return draft(userId,draftId,false);}

    @Transactional
    public Map<String,Object> update(long userId,String draftId,long expectedRevision,CaseInput input,Boolean shareOriginContent){
        Map<String,Object> row=authorizedRow(userId,draftId);editableDataset(userId,String.valueOf(row.get("target_dataset_id")));if(number(row,"created_by")!=userId)throw new AccessDeniedException();String previousStatus=String.valueOf(row.get("review_status"));
        if("PUBLISHED".equals(row.get("review_status")))throw new IllegalArgumentException("Published drafts are immutable");
        if(number(row,"revision")!=expectedRevision)throw new ManagementConflictException("Draft revision conflict");
        validatePayload(input);long revision=expectedRevision+1;Map<String,Object> stored=new LinkedHashMap<>();stored.put("caseInput",input);stored.put("questionHash",questionHash(input.turns().stream().map(TurnInput::question).toList()));
        boolean effectiveShare=resolveShareOriginContent(shareOriginContent,row.get("share_origin_content"));
        int count=jdbc.update("UPDATE rag_evaluation_case_drafts SET content_json=?,share_origin_content=?,review_status='DRAFT',reviewed_by=NULL,reviewed_at=NULL,review_note=NULL,revision=?,updated_at=? WHERE draft_id=? AND revision=?",
                write(stored),effectiveShare,revision,Timestamp.from(Instant.now()),draftId,expectedRevision);if(count!=1)throw new ManagementConflictException("Draft revision conflict");
        audit(draftId,revision,"EDIT",previousStatus,userId,null);return draft(userId,draftId,false);
    }

    @Transactional public void delete(long userId,String draftId,long expectedRevision){Map<String,Object> row=authorizedRow(userId,draftId);if(number(row,"created_by")!=userId)throw new AccessDeniedException();if("PUBLISHED".equals(row.get("review_status"))||number(row,"revision")!=expectedRevision)throw new ManagementConflictException("Draft cannot be deleted or revision conflicts");jdbc.update("DELETE FROM rag_evaluation_case_drafts WHERE draft_id=? AND revision=?",draftId,expectedRevision);}

    @Transactional public Map<String,Object> submit(long userId,String draftId,long expectedRevision){Map<String,Object> row=authorizedRow(userId,draftId);if(number(row,"created_by")!=userId)throw new AccessDeniedException();String old=String.valueOf(row.get("review_status"));if(!Set.of("DRAFT","REJECTED").contains(old))throw new IllegalArgumentException("Only draft or rejected content can be submitted");Map<String,Object> content=readMap(String.valueOf(row.get("content_json")));validatePayload(readCase(content));long next=expectedRevision+1;casStatus(draftId,expectedRevision,old,"PENDING_REVIEW",userId,null);audit(draftId,next,"SUBMIT",old,userId,null);return draft(userId,draftId,false);}

    @Transactional public List<Map<String,Object>> batchSubmit(long userId,List<DraftRevision> drafts){if(drafts==null||drafts.isEmpty()||drafts.size()>settings.maxBatch())throw new IllegalArgumentException("Invalid draft batch");return drafts.stream().map(d->submit(userId,d.draftId(),d.expectedRevision())).toList();}

    @Transactional public Map<String,Object> review(long userId,String draftId,long expectedRevision,ReviewInput input){if(input==null||input.decision()==null)throw new IllegalArgumentException("Review decision is required");Map<String,Object> row=authorizedRow(userId,draftId);if(!"PENDING_REVIEW".equals(row.get("review_status")))throw new IllegalArgumentException("Draft is not pending review");if(number(row,"revision")!=expectedRevision)throw new ManagementConflictException("Draft revision conflict");long creator=number(row,"created_by");if(settings.strictReview()&&creator==userId)throw new AccessDeniedException();String next=switch(input.decision()){case APPROVE->"APPROVED";case REJECT->"REJECTED";case RETURN->"DRAFT";};casStatus(draftId,expectedRevision,"PENDING_REVIEW",next,userId,input.note());audit(draftId,expectedRevision+1,input.decision().name(),"PENDING_REVIEW",userId,input.note());return draft(userId,draftId,false);}

    @Transactional public Map<String,Object> publish(long userId,String draftId,long expectedDraftRevision,long expectedDatasetRevision,boolean confirmSharedPublication){if(!confirmSharedPublication)throw new IllegalArgumentException("Confirm that curated content may be published to the target dataset");Map<String,Object> row=authorizedRow(userId,draftId);if("PUBLISHED".equals(row.get("review_status"))&&row.get("published_case_id")!=null)return Map.of("status","PUBLISHED","caseId",row.get("published_case_id"),"idempotent",true);if(!"APPROVED".equals(row.get("review_status")))throw new IllegalArgumentException("Draft requires approval before publication");if(number(row,"revision")!=expectedDraftRevision)throw new ManagementConflictException("Draft revision conflict");
        Map<String,Object> stored=readMap(String.valueOf(row.get("content_json")));CaseInput caseInput=readCase(stored);CaseInput publishInput=new CaseInput(caseInput.caseCode(),caseInput.name(),caseInput.description(),caseInput.difficulty(),caseInput.tags(),caseInput.enabled(),caseInput.sortOrder(),caseInput.turns(),expectedDatasetRevision);
        CaseView created=datasets.saveCase(userId,String.valueOf(row.get("target_dataset_id")),null,publishInput);long datasetRevision=datasets.get(userId,String.valueOf(row.get("target_dataset_id"))).revision();long next=expectedDraftRevision+1;int count=jdbc.update("UPDATE rag_evaluation_case_drafts SET review_status='PUBLISHED',published_case_id=?,revision=?,updated_at=? WHERE draft_id=? AND review_status='APPROVED' AND revision=?",created.id(),next,Timestamp.from(Instant.now()),draftId,expectedDraftRevision);if(count!=1)throw new ManagementConflictException("Draft changed before publication");audit(draftId,next,"PUBLISH","APPROVED",userId,"Shared publication explicitly confirmed");return Map.of("status","PUBLISHED","caseId",created.id(),"caseCode",created.caseCode(),"datasetRevision",datasetRevision,"idempotent",false);}

    public List<Map<String,Object>> reviews(long userId,String draftId){authorizedRow(userId,draftId);return jdbc.query("SELECT action,previous_status,new_status,reviewer_id,review_note,created_at,draft_revision FROM rag_evaluation_case_draft_reviews WHERE draft_id=? ORDER BY created_at,review_id",(rs,n)->Map.of("action",rs.getString("action"),"previousStatus",rs.getString("previous_status"),"newStatus",rs.getString("new_status"),"reviewerId",rs.getLong("reviewer_id"),"note",Objects.toString(rs.getString("review_note"),""),"createdAt",rs.getTimestamp("created_at").toInstant(),"revision",rs.getLong("draft_revision")),draftId);}

    public Map<String,Object> publishedSource(long userId,String caseId){List<String> ids=jdbc.queryForList("SELECT draft_id FROM rag_evaluation_case_drafts WHERE published_case_id=? AND review_status='PUBLISHED'",String.class,caseId);if(ids.isEmpty())throw new IllegalArgumentException("Published case source is unavailable");Map<String,Object> row=authorizedRow(userId,ids.get(0));boolean reveal=number(row,"created_by")==userId||storedShareOriginContent(row.get("share_origin_content"));Object source=reveal?readMap(String.valueOf(row.get("source_snapshot_json"))):Map.of("redacted",true,"reason","ORIGIN_PRIVATE_TO_CREATOR");Object reference=reveal?readMap(String.valueOf(row.get("origin_reference_json"))):Map.of("redacted",true,"reason","ORIGIN_PRIVATE_TO_CREATOR");return Map.of("caseId",caseId,"draftId",ids.get(0),"originType",row.get("origin_type"),"originReference",reference,"sourceSnapshot",source);}

    @Transactional public List<Map<String,Object>> batchReview(long userId,List<BatchReviewItem> items){if(items==null||items.isEmpty()||items.size()>settings.maxBatch()||items.stream().map(BatchReviewItem::draftId).distinct().count()!=items.size())throw new IllegalArgumentException("Invalid draft batch");List<Map<String,Object>> result=new ArrayList<>();for(BatchReviewItem item:items)result.add(review(userId,item.draftId(),item.expectedRevision(),item.review()));return result;}
    @Transactional public List<Map<String,Object>> batchPublish(long userId,List<PublishItem> items,boolean confirmSharedPublication){if(items==null||items.isEmpty()||items.size()>settings.maxBatch())throw new IllegalArgumentException("Invalid batch size");return items.stream().map(i->publish(userId,i.draftId(),i.expectedDraftRevision(),i.expectedDatasetRevision(),confirmSharedPublication)).toList();}

    @Transactional
    public BatchPublishResult batchPublishRevisioned(long userId, List<RevisionedPublishItem> items,
            Map<String, Long> expectedDatasetRevisions, boolean confirmSharedPublication) {
        if (items == null || items.isEmpty() || items.size() > settings.maxBatch()
                || items.stream().anyMatch(item -> item == null || item.draftId() == null
                        || item.draftId().isBlank() || item.expectedDraftRevision() < 1)
                || items.stream().map(RevisionedPublishItem::draftId).distinct().count() != items.size())
            throw new IllegalArgumentException("Invalid batch size or duplicate draft ID");
        if (!confirmSharedPublication) throw new IllegalArgumentException("Confirm that curated content may be published to the target dataset");
        Map<String, String> datasetByDraft = new LinkedHashMap<>();
        for (RevisionedPublishItem item : items) {
            Map<String, Object> row = authorizedRow(userId, item.draftId());
            if (!"APPROVED".equals(row.get("review_status"))
                    && !"PUBLISHED".equals(row.get("review_status")))
                throw new IllegalArgumentException("Draft requires approval before publication");
            if (!"PUBLISHED".equals(row.get("review_status")) && number(row, "revision") != item.expectedDraftRevision())
                throw new ManagementConflictException("Draft revision conflict");
            datasetByDraft.put(item.draftId(), String.valueOf(row.get("target_dataset_id")));
        }
        Set<String> targetDatasets = new LinkedHashSet<>(datasetByDraft.values());
        Map<String, Long> nextRevision = validateInitialDatasetRevisions(expectedDatasetRevisions, targetDatasets);
        Map<String, Map<String, Object>> resultByDraft = new LinkedHashMap<>();
        List<RevisionedPublishItem> lockOrder = items.stream()
                .sorted(java.util.Comparator.comparing((RevisionedPublishItem item) -> datasetByDraft.get(item.draftId()))
                        .thenComparing(RevisionedPublishItem::draftId)).toList();
        for (RevisionedPublishItem item : lockOrder) {
            String datasetId = datasetByDraft.get(item.draftId());
            Map<String, Object> published = publish(userId, item.draftId(), item.expectedDraftRevision(),
                    nextRevision.get(datasetId), true);
            resultByDraft.put(item.draftId(), published);
            if (!Boolean.TRUE.equals(published.get("idempotent"))) nextRevision.compute(datasetId, (key, revision) -> revision + 1);
        }
        List<Map<String, Object>> orderedResults = items.stream().map(item -> resultByDraft.get(item.draftId())).toList();
        Map<String, Long> finalRevisions = new TreeMap<>();
        for (String datasetId : targetDatasets) finalRevisions.put(datasetId, datasets.get(userId, datasetId).revision());
        return new BatchPublishResult(orderedResults, Map.copyOf(finalRevisions));
    }

    static Map<String, Long> validateInitialDatasetRevisions(Map<String, Long> revisions, Set<String> targetDatasets) {
        if (revisions == null || !revisions.keySet().equals(targetDatasets)
                || revisions.values().stream().anyMatch(value -> value == null || value < 1))
            throw new IllegalArgumentException("expectedDatasetRevisions must contain exactly one initial revision per target dataset");
        return new LinkedHashMap<>(new TreeMap<>(revisions));
    }

    private List<OriginTurn> loadHistoryTurns(long userId,HistoryRequest request){long total;try{total=history.totalTurns(userId,request.conversationId());}catch(IllegalArgumentException denied){throw new IllegalArgumentException("CONVERSATION_UNAVAILABLE_OR_FORBIDDEN");}
        List<ConversationHistoryService.Turn> selected=history.findContinuousTurns(userId,request.conversationId(),request.requestIds());
        if(selected.size()==request.requestIds().size())return selected.stream().map(t->{ChatTraceService.Trace trace=traces.findByRequestId(userId,request.conversationId(),t.requestId());return new OriginTurn(t.requestId(),t,t.question(),t.answer(),trace,trace==null?"TRACE_UNAVAILABLE":trace.status());}).toList();
        if(request.requestIds().size()==1){String id=request.requestIds().get(0);ChatTraceService.Trace trace=traces.findByRequestId(userId,request.conversationId(),id);if(trace!=null&&"FAILED".equals(trace.status()))return List.of(new OriginTurn(id,null,trace.question(),null,trace,"FAILED"));}
        List<ConversationHistoryService.Turn> exact=request.requestIds().stream().map(id->history.findByRequestId(userId,request.conversationId(),id)).toList();
        if(exact.stream().anyMatch(Objects::isNull))throw new IllegalArgumentException(total==0?"HISTORY_EXPIRED_OR_UNAVAILABLE":"HISTORY_TURN_EXPIRED_OR_UNAVAILABLE");
        throw new IllegalArgumentException("HISTORY_TURNS_NOT_CONTIGUOUS");}

    private CaseInput caseInputWithAnswers(CaseInput input,List<OriginTurn> origin,boolean useOriginal,long revision){List<TurnInput> turns=new ArrayList<>();for(int i=0;i<input.turns().size();i++){TurnInput current=input.turns().get(i);String answer=current.referenceAnswer();if(useOriginal&&(answer==null||answer.isBlank())&&i<origin.size())answer=origin.get(i).answer;turns.add(new TurnInput(i+1,current.question(),current.evaluationEnabled(),answer,current.expectedAnswerBehavior(),current.expectedRoute(),current.requiredKeywords(),current.forbiddenKeywords(),current.referenceFacts(),current.notes(),current.expectedSources()));}return new CaseInput(input.caseCode(),input.name(),input.description(),input.difficulty(),input.tags(),input.enabled(),input.sortOrder(),turns,revision);}

    private Map<String,Object> historySnapshot(long userId,List<OriginTurn> origin,boolean includeContent){List<Map<String,Object>> turns=new ArrayList<>();for(OriginTurn t:origin){Map<String,Object> item=new LinkedHashMap<>();item.put("requestId",t.requestId);item.put("turnId",t.turn==null?null:t.turn.turnId());item.put("turnIndex",t.turn==null?null:t.turn.turnIndex());item.put("originalQuestion",includeContent?t.question:null);item.put("originalAnswer",includeContent?t.answer:null);item.put("traceStatus",t.trace==null?"UNAVAILABLE":t.trace.status());item.put("actualRoute",actualRoute(t.trace));item.put("actualSources",sourceIdentities(userId,t.turn));item.put("citedSources",citedSources(userId,t.trace));turns.add(item);}return Map.of("turns",turns,"contentSharedForReview",includeContent);}
    private List<Map<String,Object>> sourceIdentities(long userId,ConversationHistoryService.Turn turn){if(turn==null)return List.of();return turn.sources().stream().filter(s->s.source()!=null).map(s->{ChunkSearchHit c=s.source();boolean visible=documentScopes.canReadDocument(userId,c.documentId());boolean available=visible&&s.available()&&isCompletedIngestion(c.documentId(),c.ingestionId());Map<String,Object> item=new LinkedHashMap<>();item.put("documentId",visible?c.documentId():null);item.put("ingestionId",visible?c.ingestionId():null);item.put("chunkIndex",visible?c.chunkIndex():null);item.put("fileNameSnapshot",visible?c.fileName():null);item.put("citationNumber",s.number());item.put("available",available);item.put("unavailableReason",!visible?"DOCUMENT_PERMISSION_OR_DELETION":available?null:"DOCUMENT_VERSION_UNAVAILABLE");return item;}).toList();}
    private List<Map<String,Object>> citedSources(long userId,ChatTraceService.Trace trace){if(trace==null)return List.of();return trace.steps().stream().filter(s->"answer_citation_mapping".equals(s.get("step"))).flatMap(s->listOfMaps(s.get("citedSources")).stream()).map(s->{String documentId=Objects.toString(s.get("documentId"),null);boolean visible=documentId!=null&&documentScopes.canReadDocument(userId,documentId);Map<String,Object> item=new LinkedHashMap<>();item.put("documentId",visible?documentId:null);item.put("ingestionId",visible?s.get("ingestionId"):null);item.put("chunkIndex",visible?s.get("chunkIndex"):null);item.put("citation",s.get("citation"));item.put("available",visible);return item;}).toList();}
    private Set<Integer> citedNumbers(ChatTraceService.Trace trace){if(trace==null)return Set.of();Set<Integer> result=new LinkedHashSet<>();for(Map<String,Object> step:trace.steps())if("answer_citation_mapping".equals(step.get("step")))for(Map<String,Object> c:listOfMaps(step.get("citedSources")))if(c.get("citation") instanceof Number n)result.add(n.intValue());return result;}
    private String traceValue(ChatTraceService.Trace trace,String stepName,String key){if(trace==null)return null;for(Map<String,Object> step:trace.steps())if(stepName.equals(step.get("step"))&&step.get(key)!=null)return String.valueOf(step.get(key));return null;}
    private String actualRoute(ChatTraceService.Trace trace){String selected=traceValue(trace,"route_selected","route");return selected==null?traceValue(trace,"route_decided","provisionalRoute"):selected;}
    private String actualBehavior(OriginTurn turn){if("FAILED".equals(turn.status))return "TECHNICAL_ERROR";if(turn.trace!=null){if(turn.trace.steps().stream().anyMatch(s->"clarification_required".equals(s.get("step"))))return "CLARIFY";if(turn.trace.steps().stream().anyMatch(s->"answer_withheld".equals(s.get("step"))))return "REFUSE";}return turn.answer==null?"UNKNOWN":"ANSWER";}
    static boolean requiresSuccessfulConfirmation(ExecutionStatus executionStatus,ScoreStatus scoringStatus,EvaluationTaskDtos.ReviewRecord review){return executionStatus==ExecutionStatus.SUCCESS&&scoringStatus==ScoreStatus.PASS&&(review==null||!"FAIL".equals(review.outcome()));}
    static List<TurnResultView> selectEvaluationResultContext(List<TurnResultView> rows,TurnResultView target,List<String> contextIds,int maxTurns){if(contextIds==null)contextIds=List.of();if(contextIds.size()>=maxTurns||contextIds.contains(target.turnResultId())||contextIds.stream().distinct().count()!=contextIds.size())throw new IllegalArgumentException("Invalid preceding result selection");Map<String,TurnResultView> byId=rows.stream().collect(java.util.stream.Collectors.toMap(TurnResultView::turnResultId,r->r,(left,right)->left));List<TurnResultView> preceding=new ArrayList<>();for(String id:contextIds){TurnResultView item=byId.get(id);if(item==null)throw new IllegalArgumentException("A preceding evaluation result is unavailable");preceding.add(item);}preceding.sort(java.util.Comparator.comparingInt(TurnResultView::turnIndex));if(preceding.stream().anyMatch(r->!Objects.equals(r.caseCode(),target.caseCode())||r.turnIndex()>=target.turnIndex()))throw new IllegalArgumentException("Preceding results must belong to the same case and occur before the target turn");for(int i=1;i<preceding.size();i++)if(preceding.get(i).turnIndex()!=preceding.get(i-1).turnIndex()+1)throw new IllegalArgumentException("Selected preceding turns must be consecutive");if(!preceding.isEmpty()&&preceding.get(preceding.size()-1).turnIndex()!=target.turnIndex()-1)throw new IllegalArgumentException("Selected context must end immediately before the target turn");List<TurnResultView> selected=new ArrayList<>(preceding);selected.add(target);return List.copyOf(selected);}
    private boolean scopeCompatible(DatasetView dataset,DocumentSummary doc){if(doc==null||dataset.scopeMode()==ScopeMode.NOT_REQUIRED)return false;return dataset.scopeMode()!=ScopeMode.SPECIFIC||dataset.knowledgeBaseIds().contains(doc.knowledgeBaseId());}
    private boolean isCompletedIngestion(String documentId,String ingestionId){if(ingestionId==null)return false;Long count=jdbc.queryForObject("SELECT COUNT(*) FROM rag_ingestions WHERE document_id=? AND ingestion_id=? AND status='COMPLETED'",Long.class,documentId,ingestionId);return count!=null&&count>0;}

    private String insertDraft(String id,DatasetView dataset,long userId,String originType,Map<String,Object> originRef,String originHash,CaseInput content,Map<String,Object> sourceSnapshot,boolean shared,String questionHash,Instant now){validatePayload(content);Map<String,Object> stored=new LinkedHashMap<>();stored.put("caseInput",content);stored.put("questionHash",questionHash);try{jdbc.update("INSERT INTO rag_evaluation_case_drafts(draft_id,institution_id,target_dataset_id,origin_type,origin_reference_json,origin_hash,content_json,source_snapshot_json,share_origin_content,review_status,revision,created_by,expected_dataset_revision,expires_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,'DRAFT',1,?,?,?,?,?)",id,dataset.institutionId(),dataset.id(),originType,write(originRef),originHash,write(stored),write(sourceSnapshot),shared,userId,dataset.revision(),Timestamp.from(now.plus(settings.retentionDays(),ChronoUnit.DAYS)),Timestamp.from(now),Timestamp.from(now));return id;}catch(DuplicateKeyException duplicate){String existing=existingDraft(dataset.id(),originHash);if(existing!=null)return existing;throw new ManagementConflictException("A draft already exists for this source");}}
    private Map<String,Object> draft(long userId,String id,boolean idempotent){Map<String,Object> row=authorizedRow(userId,id);boolean shared=storedShareOriginContent(row.get("share_origin_content"));boolean reveal=number(row,"created_by")==userId||shared;Map<String,Object> response=new LinkedHashMap<>();response.put("draftId",id);response.put("targetDatasetId",row.get("target_dataset_id"));response.put("originType",row.get("origin_type"));response.put("reviewStatus",row.get("review_status"));response.put("revision",number(row,"revision"));response.put("createdBy",row.get("created_by"));response.put("reviewedBy",row.get("reviewed_by"));response.put("reviewNote",row.get("review_note"));response.put("publishedCaseId",row.get("published_case_id"));response.put("expectedDatasetRevision",number(row,"expected_dataset_revision"));response.put("shareOriginContent",shared);response.put("originReference",reveal?readMap(String.valueOf(row.get("origin_reference_json"))):Map.of("redacted",true,"reason","ORIGIN_PRIVATE_TO_CREATOR"));response.put("caseInput",readCase(readMap(String.valueOf(row.get("content_json")))));response.put("sourceSnapshot",reveal?readMap(String.valueOf(row.get("source_snapshot_json"))):Map.of("redacted",true,"reason","ORIGIN_PRIVATE_TO_CREATOR"));response.put("duplicate",idempotent);response.put("createdAt",row.get("created_at"));response.put("updatedAt",row.get("updated_at"));response.put("riskNotice","Original assistant answers are unverified and are not reference answers unless explicitly selected by the creator.");return response;}
    private Map<String,Object> authorizedRow(long userId,String id){Map<String,Object> row=jdbc.query("SELECT * FROM rag_evaluation_case_drafts WHERE draft_id=? AND expires_at>=CURRENT_TIMESTAMP(6)",rs->{if(!rs.next())return null;Map<String,Object> m=new LinkedHashMap<>();for(String key:List.of("draft_id","institution_id","target_dataset_id","origin_type","origin_reference_json","origin_hash","content_json","source_snapshot_json","share_origin_content","review_status","revision","created_by","reviewed_by","reviewed_at","review_note","published_case_id","expected_dataset_revision","expires_at","created_at","updated_at"))m.put(key,rs.getObject(key));return m;},id);if(row==null)throw new IllegalArgumentException("Draft not found or expired");datasets.get(userId,String.valueOf(row.get("target_dataset_id")));return row;}
    private void casStatus(String id,long revision,String old,String next,long actor,String note){int count=jdbc.update("UPDATE rag_evaluation_case_drafts SET review_status=?,reviewed_by=?,reviewed_at=?,review_note=?,revision=revision+1,updated_at=? WHERE draft_id=? AND review_status=? AND revision=?",next,actor,Timestamp.from(Instant.now()),note,Timestamp.from(Instant.now()),id,old,revision);if(count!=1)throw new ManagementConflictException("Draft revision conflict");}
    private void audit(String id,long revision,String action,String old,long user,String note){jdbc.update("INSERT INTO rag_evaluation_case_draft_reviews(review_id,draft_id,draft_revision,action,previous_status,new_status,reviewer_id,review_note,created_at) VALUES(?,?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),id,revision,action,old,"EDIT".equals(action)?"DRAFT":action.equals("PUBLISH")?"PUBLISHED":action.equals("SUBMIT")?"PENDING_REVIEW":action.equals("APPROVE")?"APPROVED":action.equals("REJECT")?"REJECTED":"DRAFT",user,note,Timestamp.from(Instant.now()));}
    private String existingDraft(String dataset,String originHash){List<String> ids=jdbc.queryForList("SELECT draft_id FROM rag_evaluation_case_drafts WHERE target_dataset_id=? AND origin_hash=?",String.class,dataset,originHash);return ids.isEmpty()?null:ids.get(0);}
    private boolean hasQuestionSequence(String dataset,String hash){Long count=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_case_drafts WHERE target_dataset_id=? AND JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.questionHash'))=?",Long.class,dataset,hash);if(count!=null&&count>0)return true;Map<String,List<String>> cases=new LinkedHashMap<>();jdbc.query("SELECT c.case_id,t.question FROM rag_evaluation_cases c JOIN rag_evaluation_turns t ON t.case_id=c.case_id WHERE c.dataset_id=? ORDER BY c.case_id,t.turn_index",rs->{cases.computeIfAbsent(rs.getString(1),k->new ArrayList<>()).add(rs.getString(2));},dataset);return cases.values().stream().anyMatch(q->questionHash(q).equals(hash));}
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${rag.evaluation.drafts.cleanup-delay-ms:3600000}")
    public void cleanupExpired(){jdbc.update("DELETE FROM rag_evaluation_case_drafts WHERE expires_at<CURRENT_TIMESTAMP(6) AND review_status<>'PUBLISHED'");jdbc.update("UPDATE rag_evaluation_case_drafts SET source_snapshot_json=JSON_OBJECT('redacted',TRUE,'reason','RETENTION_EXPIRED'),origin_reference_json=JSON_OBJECT('retained',TRUE,'reason','RETENTION_EXPIRED') WHERE expires_at<CURRENT_TIMESTAMP(6) AND review_status='PUBLISHED'");}
    private void validatePayload(CaseInput input){if(input==null||input.turns()==null||input.turns().isEmpty()||input.turns().size()>settings.maxTurns())throw new IllegalArgumentException("Draft must contain 1 to configured max turns");if(input.caseCode()==null||input.caseCode().isBlank()||input.name()==null||input.name().isBlank())throw new IllegalArgumentException("caseCode and name are required");for(TurnInput turn:input.turns())if(turn==null||turn.question()==null||turn.question().isBlank())throw new IllegalArgumentException("Draft questions are required");if(write(input).length()>settings.maxPayloadCharacters())throw new IllegalArgumentException("Draft payload exceeds the configured size");}
    private DatasetView editableDataset(long userId,String datasetId){DatasetView dataset=datasets.get(userId,datasetId);if(dataset.status()==DatasetStatus.ARCHIVED)throw new ManagementConflictException("Archived datasets are read-only; restore before editing");return dataset;}
    private CaseInput readCase(Map<String,Object> content){Object value=content.get("caseInput");return json.convertValue(value==null?content:value,CaseInput.class);}
    private Map<String,Object> readMap(String value){try{return json.readValue(value,new TypeReference<Map<String,Object>>(){});}catch(Exception e){return Map.of();}}
    private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("Unable to serialize draft",e);}}
    private String canonicalJson(Object value){if(value instanceof Map<?,?> map){Map<String,Object> sorted=new TreeMap<>();map.forEach((key,item)->sorted.put(String.valueOf(key),item));Map<String,Object> normalized=new LinkedHashMap<>();sorted.forEach((key,item)->normalized.put(key,canonicalValue(item)));return write(normalized);}return write(canonicalValue(value));}
    private Object canonicalValue(Object value){if(value instanceof Map<?,?> map){Map<String,Object> sorted=new TreeMap<>();map.forEach((key,item)->sorted.put(String.valueOf(key),canonicalValue(item)));return sorted;}if(value instanceof List<?> list)return list.stream().map(this::canonicalValue).toList();return value;}
    private String questionHash(List<String> questions){return hash(questions.stream().map(this::normalize).reduce((a,b)->a+"\u001f"+b).orElse(""));}
    private String normalize(String value){return Normalizer.normalize(value==null?"":value,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+"," ").trim();}
    private String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    static boolean storedShareOriginContent(Object current){return Boolean.TRUE.equals(current)||current instanceof Number number&&number.intValue()!=0;}
    static boolean resolveShareOriginContent(Boolean requested,Object current){return requested==null?storedShareOriginContent(current):requested;}
    private String newCaseCode(){return "CHAT-"+UUID.randomUUID().toString().substring(0,8).toUpperCase(Locale.ROOT);}
    private <T extends Enum<T>> T enumValue(Class<T> type,String value){if(value==null)return null;try{return Enum.valueOf(type,value);}catch(IllegalArgumentException ignored){return null;}}
    private Map<String,Object> issue(String code,String message){return Map.of("code",code,"message",message);}
    private List<Map<String,Object>> listOfMaps(Object value){if(!(value instanceof List<?> list))return List.of();return list.stream().filter(Map.class::isInstance).map(x->{Map<String,Object> result=new LinkedHashMap<>();((Map<?,?>)x).forEach((k,v)->result.put(String.valueOf(k),v));return result;}).toList();}
    private long number(Map<String,Object> row,String field){Object value=row.get(field);return value instanceof Number n?n.longValue():Long.parseLong(String.valueOf(value));}
    private void requireHistoryRequest(HistoryRequest request){if(request==null||request.datasetId()==null||request.conversationId()==null||request.requestIds()==null||request.requestIds().isEmpty()||request.requestIds().size()>settings.maxTurns()||request.requestIds().stream().distinct().count()!=request.requestIds().size())throw new IllegalArgumentException("Invalid history selection");if(request.scoredRequestIds()!=null&&(!request.requestIds().containsAll(request.scoredRequestIds())||request.scoredRequestIds().stream().distinct().count()!=request.scoredRequestIds().size()||(!request.scoredRequestIds().isEmpty()&&request.scoredRequestIds().stream().noneMatch(request.requestIds()::contains))))throw new IllegalArgumentException("Scored request IDs must belong to selected turns");}
    private void checkPage(int page,int size){if(page<0||size<1||size>100)throw new IllegalArgumentException("page and size are outside supported range");}
    private void validateBatch(List<String> ids){if(ids==null||ids.isEmpty()||ids.size()>settings.maxBatch()||ids.stream().distinct().count()!=ids.size())throw new IllegalArgumentException("Invalid draft batch");}
    private List<TurnResultView> allResults(long userId,String taskId){List<TurnResultView> result=new ArrayList<>();int page=0;while(true){PagedResult<TurnResultView> batch=tasks.caseResults(userId,taskId,page++,100,null,null,null);result.addAll(batch.items());if(result.size()>=batch.totalElements()||batch.items().isEmpty())break;}return result;}

    public record HistoryRequest(String datasetId,String conversationId,List<String> requestIds,List<String> scoredRequestIds,boolean includeOriginalContent){}
    public record DuplicateCheckRequest(String datasetId,List<String> questions,String originType,Map<String,Object> sourceReference){}
    public record SourceValidationRequest(String datasetId,String draftId,List<SourceValidationTurn> turns){}
    public record SourceValidationTurn(Integer turnIndex,List<ExpectedSourceInput> sources){}
    public record SourcePreviewRequest(String draftId,List<SourceLocator> sources,Integer maxCharacters){}
    public record SourceLocator(int turnIndex,int sourceIndex){}
    public record CreateHistoryDraft(HistoryRequest history,CaseInput caseInput,boolean useOriginalAnswersAsReference){}
    public record AuthoredDraftRequest(String datasetId,String originType,CaseInput caseInput,Map<String,Object> sourceReference){}
    public record EvaluationResultRequest(String datasetId,String taskId,String turnResultId,String caseCode,String name,boolean includeSuccessful,boolean shareOriginContent,List<String> contextTurnResultIds){}
    public record ReviewInput(ReviewDecision decision,String note){}
    public enum ReviewDecision { APPROVE, REJECT, RETURN }
    public record PublishItem(String draftId,long expectedDraftRevision,long expectedDatasetRevision){}
    public record RevisionedPublishItem(String draftId,long expectedDraftRevision){}
    public record BatchPublishResult(List<Map<String,Object>> results,Map<String,Long> finalDatasetRevisions){}
    public record DraftRevision(String draftId,long expectedRevision){}
    public record BatchReviewItem(String draftId,long expectedRevision,ReviewInput review){}
    public record DraftSearchFilter(String datasetId,List<String> datasetIds,String status,String reviewStatus,
            String originType,Long createdBy,String keyword,Instant createdFrom,Instant createdTo,
            Instant updatedFrom,Instant updatedTo,String sort,String direction) {
        public static DraftSearchFilter empty() {
            return new DraftSearchFilter(null,List.of(),null,null,null,null,null,null,null,null,null,"updatedAt","DESC");
        }
    }
    private record QueryParts(String fromWhere,List<Object> parameters){}
    private record OriginTurn(String requestId,ConversationHistoryService.Turn turn,String question,String answer,ChatTraceService.Trace trace,String status){}
}
