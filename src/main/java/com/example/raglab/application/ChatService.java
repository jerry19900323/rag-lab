package com.example.raglab.application;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

/** Selects related history and document evidence before generating an answer. */
@Service
public class ChatService {
    private static final Logger logger = LoggerFactory.getLogger(ChatService.class);

    private final ChunkSearchService search;
    private final ModelSelectionResolver models;
    private final ChatCompletionClient completion;
    private final ConversationHistoryService history;
    private final DocumentMetadataQuery documents;
    private final ChatTraceService traces;
    private final ElasticsearchChunkSearch profileSearch;
    private final MetadataFieldRegistry metadataFieldRegistry;

    @Value("${rag.chat.document-profile-candidates:5}")
    private int documentProfileCandidates = 5;
    @Value("${rag.chat.document-selection-limit:3}")
    private int documentSelectionLimit = 3;
    @Value("${rag.chat.retrieval-expansion-enabled:true}")
    private boolean retrievalExpansionEnabled = true;
    @Value("${rag.chat.retrieval-expansion-max:1}")
    private int retrievalExpansionMax = 1;

    @org.springframework.beans.factory.annotation.Autowired
    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch, MetadataFieldRegistry metadataFieldRegistry) {
        this.search = search;
        this.models = models;
        this.completion = completion;
        this.history = history;
        this.documents = documents;
        this.traces = traces;
        this.profileSearch = profileSearch;
        this.metadataFieldRegistry = metadataFieldRegistry;
    }

    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch) {
        this(search, models, completion, history, documents, traces, profileSearch,
                MetadataFieldRegistry.defaults());
    }

    public ChatResponse ask(ChatRequest request) { return ask(request, null); }

    public ChatResponse ask(ChatRequest request, Long userId) {
        TraceRun run = new TraceRun(userId, request, ignored -> {});
        try {
            run.emit(Map.of("step", "started", "message", "Preparing question"));
            PreparedAnswer prepared = prepare(request, userId, run::emit);
            if (prepared.clarificationAnswer() != null) {
                run.emit(Map.of("step", "clarification_required", "message",
                        "Cross-document identity evidence needs user clarification"));
            }
            boolean answerWithheld = prepared.clarificationAnswer() == null
                    && prepared.documentEvidenceRequired() && prepared.sources().isEmpty();
            if (answerWithheld) {
                run.emit(Map.of("step", "answer_withheld", "message",
                        "No relevant document evidence was found; the answer will not be guessed"));
            } else if (prepared.clarificationAnswer() == null) {
                run.emit(Map.of("step", "generating", "message", "Generating answer",
                        "sourceCount", prepared.sources().size()));
            }
            String answer = prepared.clarificationAnswer() != null ? prepared.clarificationAnswer()
                    : answerWithheld && prepared.retrievalFailed() ? retrievalFailedAnswer(request.question())
                    : answerWithheld ? noDocumentEvidenceAnswer(request.question())
                    : completion.complete(prepared.model(), prepared.question(), prepared.context(),
                            request.temperature(), request.maxTokens());
            run.emit(Map.of("step", "answer_generated", "message", "Answer generated",
                    "answerLength", answer.length()));
            saveConversationTurn(request, userId, answer, run::emit);
            run.save("COMPLETED", null);
            return new ChatResponse(answer, prepared.sources());
        } catch (RuntimeException exception) {
            run.saveFailure(exception);
            throw exception;
        } finally {
            run.clearRequestContext();
        }
    }

    public void stream(ChatRequest request, Consumer<List<ChunkSearchHit>> onSources,
            Consumer<String> onToken) {
        stream(request, null, onSources, onToken);
    }

    public void stream(ChatRequest request, Long userId, Consumer<List<ChunkSearchHit>> onSources,
            Consumer<String> onToken) {
        stream(request, userId, onSources, onToken, ignored -> {});
    }

    public void stream(ChatRequest request, Long userId, Consumer<List<ChunkSearchHit>> onSources,
            Consumer<String> onToken, Consumer<Map<String, Object>> onProgress) {
        TraceRun run = new TraceRun(userId, request, onProgress);
        try {
            run.emit(Map.of("step", "started", "message", "Preparing question"));
            PreparedAnswer prepared = prepare(request, userId, run::emit);
            onSources.accept(prepared.sources());
            if (prepared.clarificationAnswer() != null) {
                String clarification = prepared.clarificationAnswer();
                run.emit(Map.of("step", "clarification_required", "message",
                        "Cross-document identity evidence needs user clarification"));
                onToken.accept(clarification);
                run.emit(Map.of("step", "answer_generated", "message", "Clarification requested",
                        "answerLength", clarification.length()));
                saveConversationTurn(request, userId, clarification, run::emit);
                run.save("COMPLETED", null);
                return;
            }
            if (prepared.documentEvidenceRequired() && prepared.sources().isEmpty()) {
                String answerText = prepared.retrievalFailed()
                        ? retrievalFailedAnswer(request.question()) : noDocumentEvidenceAnswer(request.question());
                run.emit(Map.of("step", "answer_withheld", "message",
                        prepared.retrievalFailed()
                                ? "Document retrieval failed; the answer will not be guessed"
                                : "No relevant document evidence was found; the answer will not be guessed"));
                onToken.accept(answerText);
                run.emit(Map.of("step", "answer_generated", "message", "Answer generated",
                        "answerLength", answerText.length()));
                saveConversationTurn(request, userId, answerText, run::emit);
                run.save("COMPLETED", null);
                return;
            }
            run.emit(Map.of("step", "generating", "message", "Generating answer",
                    "sourceCount", prepared.sources().size()));
            StringBuilder answer = new StringBuilder();
            completion.stream(prepared.model(), prepared.question(), prepared.context(),
                    request.temperature(), request.maxTokens(), token -> {
                        answer.append(token);
                        onToken.accept(token);
                    });
            run.emit(Map.of("step", "answer_generated", "message", "Answer generated",
                    "answerLength", answer.length()));
            saveConversationTurn(request, userId, answer.toString(), run::emit);
            run.save("COMPLETED", null);
        } catch (RuntimeException exception) {
            run.saveFailure(exception);
            throw exception;
        } finally {
            run.clearRequestContext();
        }
    }

    private PreparedAnswer prepare(ChatRequest request, Long userId,
            Consumer<Map<String, Object>> onProgress) {
        if (request == null) throw new IllegalArgumentException("Chat request is required");
        onProgress.accept(Map.of("step", "selecting_answer_model",
                "message", "Resolving the answer model"));
        ModelPurpose preferred = request.mode() == ChatMode.DOCUMENT || request.mode() == ChatMode.HYBRID
                ? ModelPurpose.ANSWER : ModelPurpose.CHAT;
        ModelPurpose fallback = preferred == ModelPurpose.ANSWER ? ModelPurpose.CHAT : ModelPurpose.ANSWER;
        ResolvedModel model = models.resolve(preferred)
                .or(() -> models.resolve(fallback))
                .orElseThrow(() -> new ModelConfigurationUnavailableException(
                        "No enabled CHAT or ANSWER model is configured"));
        onProgress.accept(Map.of("step", "answer_model_selected", "message", "Answer model selected",
                "purpose", model.usageType().name(), "provider", model.provider().name(),
                "modelId", model.modelId()));

        onProgress.accept(Map.of("step", "history_loading", "message", "Loading recent conversation history"));
        List<ConversationHistoryService.Turn> turns = userId == null ? List.of()
                : history.recent(userId, request.conversationId());
        long totalTurns = userId == null ? turns.size() : history.totalTurns(userId, request.conversationId());
        onProgress.accept(Map.of("step", "history_loaded", "message", "Loaded conversation history",
                "turnCount", turns.size(), "totalTurns", totalTurns));
        onProgress.accept(Map.of("step", "routing_model_resolving",
                "message", "Resolving the routing model"));
        ResolvedModel routingModel = models.resolve(ModelPurpose.ROUTING).orElse(model);
        onProgress.accept(Map.of("step", "routing_model_selected", "message", "Routing model selected",
                "purpose", routingModel.usageType().name(), "provider", routingModel.provider().name(),
                "modelId", routingModel.modelId()));
        onProgress.accept(Map.of("step", "routing", "message",
                "Resolving references from recent conversation and preparing a standalone question"));
        // 先用有限的近期历史解析指代并改写问题，避免过早筛选丢失指代对象。
        ChatRoutingDecision decision = completion.route(routingModel, request.question(), turns);
        String retrievalQuestion = decision.searchQuery() != null && !decision.searchQuery().isBlank()
                ? decision.searchQuery() : request.question();
        onProgress.accept(Map.of("step", "route_decided", "message", "Initial route decision completed",
                "provisionalRoute", decision.route().name(), "reason", safeLogValue(decision.reason(), 180),
                "knowledgeBaseSearchIntent", decision.knowledgeBaseSearchIntent().name(),
                "crossDocumentIdentityRequired", decision.crossDocumentIdentityRequired(),
                "hasRetrievalQuery", decision.searchQuery() != null && !decision.searchQuery().isBlank(),
                "retrievalQueryLength", retrievalQuestion.length(), "historyCount", turns.size(),
                "routingModelPurpose", routingModel.usageType().name()));
        if (!turns.isEmpty()) {
            onProgress.accept(Map.of("step", "history_assessing", "message",
                    "Selecting supplemental history relevant to the resolved question",
                    "turnCount", turns.size()));
        }
        List<ChatCompletionClient.HistoryJudgment> historyJudgments = turns.isEmpty() ? List.of()
                : completion.assessHistory(routingModel, retrievalQuestion, turns);
        List<ConversationHistoryService.Turn> selectedTurns = historyJudgments.stream()
                .filter(ChatCompletionClient.HistoryJudgment::accepted)
                .map(ChatCompletionClient.HistoryJudgment::turn).toList();
        if (!turns.isEmpty()) {
            onProgress.accept(Map.of("step", "history_selected", "message", "Selected relevant history",
                    "turnCount", selectedTurns.size(), "decisions", historyJudgments.stream()
                            .map(judgment -> Map.of("question", limit(judgment.turn().question(), 300),
                                    "answer", limit(judgment.turn().answer(), 500),
                                    "accepted", judgment.accepted(), "reason", judgment.reason()))
                            .toList()));
        }
        Map<String, String> proposedMetadataFilters = decision.metadataFilters();
        Map<String, String> metadataFilters = metadataFieldRegistry.validateFilters(proposedMetadataFilters);
        Map<String, List<String>> metadataLookupTerms = metadataLookupTerms(request.question(), retrievalQuestion,
                selectedTurns, metadataFilters);
        List<String> rejectedMetadataFields = proposedMetadataFilters.keySet().stream()
                .filter(field -> !metadataFilters.containsKey(field)).toList();
        if (!proposedMetadataFilters.isEmpty()) {
            onProgress.accept(Map.of("step", "metadata_filters", "message",
                    "Validated document metadata filters", "proposedCount", proposedMetadataFilters.size(),
                    "appliedFields", List.copyOf(metadataFilters.keySet()),
                    "rejectedFields", rejectedMetadataFields));
        }
        onProgress.accept(Map.of("step", "metadata_lookup_terms", "message",
                "Prepared independent metadata lookup terms from the original question and relevant user history",
                "fieldCount", metadataLookupTerms.size(), "termCount",
                metadataLookupTerms.values().stream().mapToInt(List::size).sum(),
                "routeFilters", metadataFilters, "lookupTerms", metadataLookupTerms));
        String documentId = request.documentId();
        if (documentId == null && decision.documentHint() != null) {
            onProgress.accept(Map.of("step", "document_filter_started",
                    "message", "Checking an explicitly named filename"));
            List<DocumentSummary> matches = documents.findByExactFileName(decision.documentHint(), 2);
            if (matches.size() == 1) documentId = matches.get(0).documentId();
            onProgress.accept(Map.of("step", "document_filter", "message", "Checked document titles",
                    "hint", decision.documentHint(), "matchCount", matches.size(),
                    "applied", documentId != null));
        }
        List<String> selectedDocumentIds = List.of();
        List<DocumentProfileHit> selectedProfiles = List.of();
        java.util.Set<String> exactMetadataCandidateIds = new java.util.LinkedHashSet<>();
        String identityClarificationAnswer = null;
        // 搜索意图与回答证据要求分开判断；缺失意图按 UNCERTAIN 兼容旧路由响应。
        boolean explicitNoDocumentSearch = request.mode() == ChatMode.CHAT;
        boolean explicitDocumentMode = request.mode() == ChatMode.DOCUMENT
                || request.mode() == ChatMode.HYBRID;
        boolean explicitDocumentScope = documentId != null;
        boolean historyOnlyRoute = decision.route() == ChatRoute.HISTORY && !decision.documentEvidenceRequired()
                && decision.knowledgeBaseSearchIntent() != KnowledgeBaseSearchIntent.REQUIRED;
        boolean shouldSearchSummaries = !explicitNoDocumentSearch && (explicitDocumentMode || explicitDocumentScope
                || !historyOnlyRoute && (decision.route().usesDocuments() || decision.documentEvidenceRequired()
                        || decision.knowledgeBaseSearchIntent() != KnowledgeBaseSearchIntent.NOT_REQUIRED));
        String retrievalPlanReason = shouldSearchSummaries
                ? explicitDocumentMode ? "REQUIRED_BY_EXPLICIT_MODE"
                        : explicitDocumentScope ? "REQUIRED_BY_EXPLICIT_DOCUMENT_SCOPE"
                                : decision.knowledgeBaseSearchIntent() == KnowledgeBaseSearchIntent.REQUIRED
                                        ? "REQUIRED_BY_ROUTING_INTENT"
                                        : decision.route().usesDocuments() ? "REQUIRED_BY_ROUTE"
                                                : decision.documentEvidenceRequired()
                                                        ? "REQUIRED_BY_EVIDENCE_CONTRACT"
                                                        : "UNCERTAIN_ROUTING_INTENT"
                : explicitNoDocumentSearch ? "DISABLED_BY_EXPLICIT_MODE"
                        : historyOnlyRoute ? "HISTORY_ONLY_ROUTE" : "NOT_REQUIRED_BY_ROUTING_INTENT";
        String retrievalPlanMessage = shouldSearchSummaries ? "Document candidate search will run"
                : explicitNoDocumentSearch ? "Document search disabled by explicit mode"
                        : historyOnlyRoute ? "Document search skipped for history-only request"
                                : "Document search skipped by structured routing intent";
        onProgress.accept(Map.of("step", "retrieval_plan", "message", retrievalPlanMessage,
                "provisionalRoute", decision.route().name(), "summarySearchEnabled", shouldSearchSummaries,
                "reason", retrievalPlanReason, "mode", request.mode() == null ? "AUTO" : request.mode().name(),
                "explicitDocumentScope", explicitDocumentScope));
        boolean shouldSearchChunks = shouldSearchSummaries;
        int expansionCount = 0;
        List<String> candidateSearchFailures = new ArrayList<>();
        if (shouldSearchSummaries) {
            String candidateDocumentId = documentId;
            String profileQuery = retrievalQuestion.substring(0, Math.min(500, retrievalQuestion.length()));
            onProgress.accept(Map.of("step", "document_profile_search_started",
                    "message", "Searching document summaries", "queryLength", profileQuery.length(),
                    "candidateLimit", profileCandidateLimit(), "documentScoped", documentId != null,
                    "metadataFilterFields", List.copyOf(metadataFilters.keySet())));
            List<DocumentProfileHit> summaryProfiles = searchCandidatePath("summary_rewritten_query",
                    () -> searchProfiles(profileQuery, profileCandidateLimit(), candidateDocumentId, Map.of()),
                    candidateSearchFailures, onProgress);
            if (!request.question().equals(retrievalQuestion)) {
                List<DocumentProfileHit> originalQuestionProfiles = searchCandidatePath("summary_original_query",
                        () -> searchProfiles(request.question().substring(0,
                                Math.min(500, request.question().length())), profileCandidateLimit(),
                                candidateDocumentId, Map.of()), candidateSearchFailures, onProgress);
                summaryProfiles = mergeProfiles(summaryProfiles, originalQuestionProfiles,
                        profileCandidateLimit());
            }
            List<DocumentProfileHit> metadataProfiles = metadataFilters.isEmpty() ? List.of()
                    : searchCandidatePath("metadata_route_filters", () -> profileSearch
                            .searchDocumentProfilesByMetadata(profileCandidateLimit(), candidateDocumentId,
                                    metadataFilters),
                            candidateSearchFailures, onProgress);
            List<DocumentProfileHit> metadataTermProfiles = metadataLookupTerms.isEmpty() ? List.of()
                    : searchCandidatePath("metadata_raw_question_terms", () -> profileSearch
                            .searchDocumentProfilesByMetadataTerms(profileCandidateLimit(), candidateDocumentId,
                                    metadataLookupTerms), candidateSearchFailures, onProgress);
            metadataProfiles.stream().map(DocumentProfileHit::documentId).forEach(exactMetadataCandidateIds::add);
            metadataTermProfiles.stream().map(DocumentProfileHit::documentId).forEach(exactMetadataCandidateIds::add);
            List<DocumentProfileHit> profiles = mergeProfiles(metadataTermProfiles,
                    mergeProfiles(metadataProfiles, summaryProfiles, profileCandidateLimit()), profileCandidateLimit());
            onProgress.accept(Map.of("step", "document_candidate_sources", "message",
                    "Merged independent summary and exact metadata candidate searches",
                    "summaryCandidateCount", summaryProfiles.size(), "metadataCandidateCount",
                    metadataProfiles.size() + metadataTermProfiles.size(), "metadataTermCandidateCount",
                    metadataTermProfiles.size(), "mergedCandidateCount", profiles.size(),
                    "metadataFilterFields", List.copyOf(metadataFilters.keySet())));
            if (profiles.isEmpty() && documentId == null && retrievalExpansionEnabled
                    && retrievalExpansionMax > 0) {
                int expandedProfileSize = Math.min(20, profileCandidateLimit() * 2);
                String fallbackQuery = request.question().substring(0,
                        Math.min(500, request.question().length()));
                expansionCount++;
                onProgress.accept(Map.of("step", "document_profile_expansion_started",
                        "message", "Retrying summary search with the original question",
                        "limit", expandedProfileSize, "queryLength", fallbackQuery.length(),
                        "expansionCount", expansionCount));
                List<DocumentProfileHit> expandedSummaryProfiles = searchCandidatePath("summary_original_expansion",
                        () -> searchProfiles(fallbackQuery, expandedProfileSize, null, Map.of()),
                        candidateSearchFailures, onProgress);
                List<DocumentProfileHit> expandedMetadataProfiles = metadataFilters.isEmpty() ? List.of()
                        : searchCandidatePath("metadata_route_expansion", () -> profileSearch
                                .searchDocumentProfilesByMetadata(expandedProfileSize, null, metadataFilters),
                                candidateSearchFailures, onProgress);
                List<DocumentProfileHit> expandedMetadataTermProfiles = metadataLookupTerms.isEmpty() ? List.of()
                        : searchCandidatePath("metadata_raw_terms_expansion", () -> profileSearch
                                .searchDocumentProfilesByMetadataTerms(expandedProfileSize, null,
                                        metadataLookupTerms), candidateSearchFailures, onProgress);
                expandedMetadataProfiles.stream().map(DocumentProfileHit::documentId)
                        .forEach(exactMetadataCandidateIds::add);
                expandedMetadataTermProfiles.stream().map(DocumentProfileHit::documentId)
                        .forEach(exactMetadataCandidateIds::add);
                profiles = mergeProfiles(expandedMetadataTermProfiles,
                        mergeProfiles(expandedMetadataProfiles, expandedSummaryProfiles, expandedProfileSize),
                        expandedProfileSize);
                onProgress.accept(Map.of("step", "document_profiles_expanded",
                        "message", "Expanded summary search after no initial document candidates",
                        "candidateCount", profiles.size(), "limit", expandedProfileSize,
                        "usedOriginalQuestion", true, "expansionCount", expansionCount));
            }
            onProgress.accept(Map.of("step", "document_profiles", "message", "Found candidate documents",
                    "query", retrievalQuestion, "candidateCount", profiles.size(), "candidates", profiles.stream()
                            .map(profile -> Map.of("documentId", profile.documentId(),
                                    "documentVersion", profile.documentVersion() == null ? "UNKNOWN"
                                            : profile.documentVersion(),
                                    "summaryStatus", profile.summaryStatus() == null ? "UNKNOWN"
                                            : profile.summaryStatus(),
                                    "summaryCoverage", profile.summaryCoverage() == null ? "UNKNOWN"
                                            : profile.summaryCoverage(),
                                    "fileName", profile.fileName(), "summary",
                                    limit(profile.summary(), 500), "metadata",
                                    limit(profile.metadataDescription(), 500), "score", profile.score())).toList()));
            if (profiles.isEmpty()) {
                onProgress.accept(Map.of("step", "document_selection", "message",
                        "No matching document summaries; skipping document chunk search",
                        "selectedCount", 0, "fallback", false,
                        "reason", "No document summary matched the rewritten question"));
            } else if (!metadataFilters.isEmpty() && !metadataProfiles.isEmpty()) {
                // 路由器给出的精确 Metadata 条件已通过字段白名单校验；候选可直接进入 Chunk 证据校验，
                // 不再为同一条件额外调用一次文档筛选模型。
                selectedProfiles = metadataProfiles.stream().limit(selectionLimit()).toList();
                selectedDocumentIds = selectedProfiles.stream().map(DocumentProfileHit::documentId).toList();
                onProgress.accept(Map.of("step", "document_selection", "message",
                        "Selected exact metadata candidates for original chunk evidence review",
                        "selectedCount", selectedDocumentIds.size(), "selectionMode", "EXACT_METADATA",
                        "fallback", false));
            } else {
                onProgress.accept(Map.of("step", "document_selection_started",
                        "message", "Checking which candidate documents can answer the question",
                        "candidateCount", profiles.size()));
                List<ChatCompletionClient.DocumentJudgment> judgments =
                        completion.assessDocuments(routingModel, retrievalQuestion, profiles);
                selectedProfiles = judgments.stream().filter(ChatCompletionClient.DocumentJudgment::accepted)
                        .map(ChatCompletionClient.DocumentJudgment::profile).limit(selectionLimit()).toList();
                selectedDocumentIds = selectedProfiles.stream().map(DocumentProfileHit::documentId).toList();
                onProgress.accept(Map.of("step", "document_selection", "message",
                        "Selected documents from summaries", "selectedCount", selectedDocumentIds.size(),
                        "fallback", false, "decisions", judgments.stream()
                                .map(judgment -> Map.of("documentId", judgment.profile().documentId(),
                                        "fileName", judgment.profile().fileName(), "accepted",
                                        judgment.accepted(), "reason", judgment.reason())).toList()));
            }
        }
        List<ChunkSearchHit> sources = List.of();
        EvidenceSufficiency evidenceStatus = EvidenceSufficiency.INSUFFICIENT;
        boolean crossDocumentIdentityRequired = requiresCrossDocumentIdentityAssessment(
                decision, documentId, selectedDocumentIds);
        onProgress.accept(Map.of("step", "identity_assessment_plan", "message",
                crossDocumentIdentityRequired ? "Cross-document identity assessment is required"
                        : "Cross-document identity assessment is not required",
                "required", crossDocumentIdentityRequired, "candidateDocumentCount",
                selectedDocumentIds.stream().distinct().count(), "reason",
                crossDocumentIdentityRequired ? "ROUTING_INTENT_AND_MULTIPLE_DOCUMENTS"
                        : documentId != null ? "EXPLICIT_DOCUMENT_SCOPE_OR_SINGLE_DOCUMENT"
                                : "ORDINARY_DOCUMENT_SYNTHESIS"));
        ChatCompletionClient.CrossDocumentIdentityAssessment identityAssessment =
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable();
        if (shouldSearchChunks && !selectedDocumentIds.isEmpty()) {
            String retrievalQuery = retrievalQuestion.substring(0, Math.min(500, retrievalQuestion.length()));
            String evidenceQuery = preserveExplicitMetadataTerms(retrievalQuery, request.question(), metadataFilters);
            onProgress.accept(Map.of("step", "searching", "message", "Searching documents",
                    "queryLength", evidenceQuery.length(), "documentScope", selectedDocumentIds));
            List<ChunkSearchHit> candidates = searchSelectedDocuments(
                    evidenceQuery, selectedProfiles, request.topK(), Map.of());
            emitChunkCandidateCounts("initial", selectedDocumentIds, candidates, onProgress);
            onProgress.accept(Map.of("step", "retrieved", "message", "Found document candidates",
                    "candidateCount", candidates.size(), "candidates", candidates.stream()
                            .map(hit -> Map.of("documentId", hit.documentId(), "fileName", hit.fileName(),
                                    "chunkIndex", hit.chunkIndex(), "score", hit.score(),
                                    "contentPreview", limit(hit.content(), 500)))
                            .toList()));
            Map<String, String> selectedSummaries = selectedProfiles.stream().collect(
                    java.util.stream.Collectors.toMap(DocumentProfileHit::documentId,
                            profile -> limit(profile.summary(), 1000), (left, right) -> left));
            if (!candidates.isEmpty()) {
                onProgress.accept(Map.of("step", "evidence_assessing", "message",
                        "Checking whether retrieved chunks support the question",
                        "candidateCount", candidates.size()));
            }
            List<ChatCompletionClient.SourceJudgment> judgments = candidates.isEmpty() ? List.of()
                    : completion.assessSources(model, evidenceQuery, candidates, selectedSummaries,
                            crossDocumentIdentityRequired);
            identityAssessment = identityAssessment(judgments);
            if (!judgments.isEmpty())
                emitIdentityAssessment(identityAssessment, selectedProfiles, candidates, onProgress);
            identityClarificationAnswer = clarificationForIdentity(identityAssessment);
            evidenceStatus = judgments.isEmpty() ? EvidenceSufficiency.INSUFFICIENT
                    : judgments.get(0).sufficiency();
            onProgress.accept(Map.of("step", "evidence_assessed", "message",
                    "Assessed whether retrieved passages support the question",
                    "candidateCount", candidates.size(), "acceptedCount", judgments.stream()
                            .filter(ChatCompletionClient.SourceJudgment::accepted).count(),
                    "sufficiency", evidenceStatus.name(), "expansionCount", expansionCount));
            int currentSearchSize = request.topK();
            while ((evidenceStatus != EvidenceSufficiency.SUFFICIENT
                    || identityAssessment.status() == ChatCompletionClient.IdentityStatus.INSUFFICIENT)
                    && retrievalExpansionEnabled
                    && expansionCount < retrievalExpansionMax && currentSearchSize < 10) {
                int expandedSize = Math.min(10, currentSearchSize + request.topK());
                if (expandedSize <= currentSearchSize) break;
                expansionCount++;
                onProgress.accept(Map.of("step", "retrieval_expansion", "message",
                        "Evidence is insufficient; expanding the bounded search",
                        "reason", evidenceStatus.name(), "expansionCount", expansionCount,
                        "documentScope", selectedDocumentIds, "chunkCandidateLimit", expandedSize));
                // 证据不足时先放宽文档摘要候选，再在选中文档中扩展 Chunk 检索。
                if (documentId == null) {
                    int expandedProfileSize = Math.min(20,
                            profileCandidateLimit() * (expansionCount + 1));
                    onProgress.accept(Map.of("step", "document_profile_expansion_started",
                            "message", "Expanding summary candidate documents",
                            "candidateLimit", expandedProfileSize, "expansionCount", expansionCount));
                    List<DocumentProfileHit> expandedSummaryProfiles = searchCandidatePath(
                            "summary_evidence_expansion", () -> searchProfiles(
                                    retrievalQuery, expandedProfileSize, null, Map.of()),
                            candidateSearchFailures, onProgress);
                    if (!request.question().equals(retrievalQuery)) {
                        expandedSummaryProfiles = mergeProfiles(expandedSummaryProfiles,
                                searchCandidatePath("summary_original_evidence_expansion", () -> searchProfiles(
                                        request.question().substring(0,
                                                Math.min(500, request.question().length())), expandedProfileSize,
                                        null, Map.of()), candidateSearchFailures, onProgress), expandedProfileSize);
                    }
                    List<DocumentProfileHit> expandedMetadataProfiles = metadataFilters.isEmpty() ? List.of()
                            : searchCandidatePath("metadata_route_evidence_expansion", () -> profileSearch
                                    .searchDocumentProfilesByMetadata(expandedProfileSize, null, metadataFilters),
                                    candidateSearchFailures, onProgress);
                    List<DocumentProfileHit> expandedMetadataTermProfiles = metadataLookupTerms.isEmpty()
                            ? List.of() : searchCandidatePath("metadata_terms_evidence_expansion", () -> profileSearch
                                    .searchDocumentProfilesByMetadataTerms(expandedProfileSize, null,
                                            metadataLookupTerms), candidateSearchFailures, onProgress);
                    expandedMetadataTermProfiles.stream().map(DocumentProfileHit::documentId)
                            .forEach(exactMetadataCandidateIds::add);
                    List<DocumentProfileHit> expandedProfiles = mergeProfiles(expandedMetadataTermProfiles,
                            mergeProfiles(expandedMetadataProfiles, expandedSummaryProfiles, expandedProfileSize),
                            expandedProfileSize);
                    onProgress.accept(Map.of("step", "document_profiles_expanded",
                            "message", "Expanded candidate document search",
                            "candidateCount", expandedProfiles.size(), "limit", expandedProfileSize));
                    if (!expandedProfiles.isEmpty()) {
                        onProgress.accept(Map.of("step", "document_selection_expansion_started",
                                "message", "Checking expanded candidate documents",
                                "candidateCount", expandedProfiles.size()));
                        List<ChatCompletionClient.DocumentJudgment> expandedDocumentJudgments =
                                completion.assessDocuments(routingModel, retrievalQuery, expandedProfiles);
                        Map<String, DocumentProfileHit> profileUnion = new LinkedHashMap<>();
                        selectedProfiles.forEach(profile -> profileUnion.put(profile.documentId(), profile));
                        expandedDocumentJudgments.stream()
                                .filter(ChatCompletionClient.DocumentJudgment::accepted)
                                .map(ChatCompletionClient.DocumentJudgment::profile)
                                .forEach(profile -> profileUnion.putIfAbsent(profile.documentId(), profile));
                        selectedProfiles = profileUnion.values().stream().limit(selectionLimit()).toList();
                        selectedDocumentIds = selectedProfiles.stream()
                                .map(DocumentProfileHit::documentId).toList();
                        selectedSummaries = selectedProfiles.stream().collect(
                                java.util.stream.Collectors.toMap(DocumentProfileHit::documentId,
                                        profile -> limit(profile.summary(), 1000), (left, right) -> left));
                        onProgress.accept(Map.of("step", "document_selection_expanded",
                                "message", "Updated candidate documents after evidence review",
                                "selectedCount", selectedDocumentIds.size(),
                                "documentScope", selectedDocumentIds));
                    }
                }
                onProgress.accept(Map.of("step", "chunk_search_expansion_started",
                        "message", "Searching additional chunks within selected documents",
                        "queryLength", retrievalQuery.length(), "candidateLimit", expandedSize,
                        "documentScope", selectedDocumentIds));
                List<ChunkSearchHit> expanded = searchSelectedDocuments(
                        evidenceQuery, selectedProfiles, expandedSize, Map.of());
                emitChunkCandidateCounts("expanded", selectedDocumentIds, expanded, onProgress);
                Map<String, ChunkSearchHit> unique = new LinkedHashMap<>();
                for (ChunkSearchHit hit : candidates) unique.put(chunkKey(hit), hit);
                for (ChunkSearchHit hit : expanded) unique.putIfAbsent(chunkKey(hit), hit);
                List<ChunkSearchHit> expandedCandidates = List.copyOf(unique.values());
                if (expandedCandidates.size() > candidates.size()) {
                    onProgress.accept(Map.of("step", "evidence_reassessing",
                            "message", "Rechecking evidence after expanded retrieval",
                            "candidateCount", expandedCandidates.size()));
                    crossDocumentIdentityRequired = requiresCrossDocumentIdentityAssessment(
                            decision, documentId, selectedDocumentIds);
                    judgments = completion.assessSources(model, evidenceQuery, expandedCandidates, selectedSummaries,
                            crossDocumentIdentityRequired);
                    identityAssessment = identityAssessment(judgments);
                    if (!judgments.isEmpty())
                        emitIdentityAssessment(identityAssessment, selectedProfiles, expandedCandidates, onProgress);
                    identityClarificationAnswer = clarificationForIdentity(identityAssessment);
                    evidenceStatus = judgments.isEmpty() ? EvidenceSufficiency.INSUFFICIENT
                            : judgments.get(0).sufficiency();
                    candidates = expandedCandidates;
                    onProgress.accept(Map.of("step", "evidence_reassessed", "message",
                            "Reassessed evidence after bounded retrieval expansion",
                            "candidateCount", candidates.size(), "acceptedCount", judgments.stream()
                                    .filter(ChatCompletionClient.SourceJudgment::accepted).count(),
                            "sufficiency", evidenceStatus.name(), "expansionCount", expansionCount));
                }
                currentSearchSize = expandedSize;
            }
            sources = evidenceStatus == EvidenceSufficiency.INSUFFICIENT ? List.of()
                    : judgments.stream().filter(ChatCompletionClient.SourceJudgment::accepted)
                            .map(ChatCompletionClient.SourceJudgment::hit).limit(request.topK()).toList();
            onProgress.accept(Map.of("step", "evidence_selected", "message", "Selected document evidence",
                    "sourceCount", sources.size(), "decisions", judgments.stream()
                            .map(judgment -> Map.of("documentId", judgment.hit().documentId(),
                                    "fileName", judgment.hit().fileName(), "chunkIndex",
                                    judgment.hit().chunkIndex(), "accepted", judgment.accepted(),
                                    "reason", judgment.reason())).toList()));
        }
        if (shouldSearchChunks && selectedDocumentIds.isEmpty()) {
            onProgress.accept(Map.of("step", "evidence_assessed", "message",
                    "No document passages are available to support the answer",
                    "candidateCount", 0, "acceptedCount", 0,
                    "sufficiency", EvidenceSufficiency.INSUFFICIENT.name(), "expansionCount", expansionCount));
        }
        boolean hasAcceptedEvidence = !sources.isEmpty()
                && evidenceStatus != EvidenceSufficiency.INSUFFICIENT;
        ChatRoute route = decision.route();
        String routingReason = decision.reason();
        if (identityClarificationAnswer != null) {
            route = ChatRoute.UNCERTAIN;
            routingReason = "Original passage identity assessment requires clarification: "
                    + identityAssessment.status().name();
        } else if (hasAcceptedEvidence && !explicitNoDocumentSearch) {
            route = selectedTurns.isEmpty() ? ChatRoute.DOCUMENT : ChatRoute.BOTH;
            routingReason = "Relevant original document chunks passed evidence review; " + routingReason;
        } else if (route == ChatRoute.UNCERTAIN || request.mode() == ChatMode.UNCERTAIN) {
            route = hasAcceptedEvidence
                    ? (selectedTurns.isEmpty() ? ChatRoute.DOCUMENT : ChatRoute.BOTH)
                    : (selectedTurns.isEmpty() ? ChatRoute.GENERAL : ChatRoute.HISTORY);
            routingReason = "Final source route selected after evidence assessment; " + routingReason;
        }
        if (identityClarificationAnswer == null && explicitNoDocumentSearch && route.usesDocuments()) {
            route = route.usesHistory() && !selectedTurns.isEmpty() ? ChatRoute.HISTORY : ChatRoute.GENERAL;
            routingReason = "Document search disabled by explicit " + request.mode() + " mode; " + routingReason;
        } else if (identityClarificationAnswer == null && explicitDocumentMode && !route.usesDocuments()) {
            route = route.usesHistory() && !selectedTurns.isEmpty() ? ChatRoute.BOTH : ChatRoute.DOCUMENT;
            routingReason = "Document evidence required by explicit " + request.mode() + " mode; " + routingReason;
        } else if (identityClarificationAnswer == null && explicitDocumentScope && !route.usesDocuments()) {
            route = route.usesHistory() && !selectedTurns.isEmpty() ? ChatRoute.BOTH : ChatRoute.DOCUMENT;
            routingReason = "Document evidence restricted to the explicitly selected document; " + routingReason;
        }
        boolean finalEvidencePolicyRequired = !candidateSearchFailures.isEmpty()
                || decision.knowledgeBaseSearchIntent() == KnowledgeBaseSearchIntent.REQUIRED;
        if (!finalEvidencePolicyRequired && shouldSearchSummaries && !explicitNoDocumentSearch
                && request.mode() != ChatMode.HYBRID
                && identityClarificationAnswer == null
                && sources.isEmpty() && !route.usesDocuments() && !decision.documentEvidenceRequired()) {
            onProgress.accept(Map.of("step", "final_evidence_policy_started", "message",
                    "Checking whether a source-free answer could make unsupported entity claims"));
            ChatCompletionClient.EvidencePolicyDecision policyDecision = completion.requiresDocumentEvidence(
                    routingModel, request.question(), selectedTurns);
            finalEvidencePolicyRequired = switch (policyDecision) {
                case REQUIRED -> true;
                case NOT_REQUIRED -> false;
                // 校验器不可用不是用户要求文档依据；沿用初步结构化路由的显式来源要求。
                case UNAVAILABLE -> decision.documentEvidenceRequired();
            };
            onProgress.accept(Map.of("step", "final_evidence_policy_completed", "message",
                    policyDecision == ChatCompletionClient.EvidencePolicyDecision.UNAVAILABLE
                            ? "The source requirement check was unavailable; using the structured routing decision"
                            : finalEvidencePolicyRequired
                                    ? "The question requires evidence that was not found; free-form answering is withheld"
                                    : "The question can be answered without document evidence",
                    "status", policyDecision.name(), "documentEvidenceRequired", finalEvidencePolicyRequired,
                    "fallbackDocumentEvidenceRequired", decision.documentEvidenceRequired()));
        }
        boolean documentEvidenceRequired = !explicitNoDocumentSearch && request.mode() != ChatMode.HYBRID
                && identityClarificationAnswer == null && (route.usesDocuments() || decision.documentEvidenceRequired()
                        || decision.knowledgeBaseSearchIntent() == KnowledgeBaseSearchIntent.REQUIRED
                        || !exactMetadataCandidateIds.isEmpty() || finalEvidencePolicyRequired);
        onProgress.accept(Map.of("step", "route_selected", "message", "Selected final answer sources",
                "route", route.name(), "mode", request.mode() == null ? "AUTO" : request.mode().name(),
                "routingModelPurpose", routingModel.usageType().name(), "documentEvidenceRequired",
                documentEvidenceRequired, "evidenceStatus", evidenceStatus.name(),
                "reason", routingReason, "searchQuery", route.usesDocuments() ? retrievalQuestion : ""));
        List<ChunkSearchHit> selectedSources = sources;
        String documentContext = IntStream.range(0, selectedSources.size())
                .mapToObj(index -> "[" + (index + 1) + "] " + selectedSources.get(index).fileName() + ": "
                        + selectedSources.get(index).content().substring(0,
                                Math.min(1500, selectedSources.get(index).content().length())))
                .reduce((left, right) -> left + "\n\n" + right).orElse("");
        StringBuilder context = new StringBuilder();
        if (request.mode() == ChatMode.DOCUMENT || request.mode() == ChatMode.HYBRID) {
            context.append("Explicit answer mode: ").append(request.mode().name()).append(". ")
                    .append("Evidence source route: ").append(route.name()).append(".\n");
            if (request.mode() == ChatMode.HYBRID && sources.isEmpty()) {
                context.append("No document evidence was accepted. Do not present any claim as coming from a file; "
                        + "clearly label any general analysis.\n");
            }
        }
        if (route.usesHistory()) {
            context.append("Total completed turns in this conversation: ").append(totalTurns)
                    .append(". Use this exact number for count questions. ")
                    .append("Only the detailed turns below are available for content questions.\n");
            context.append("Conversation history (").append(selectedTurns.size())
                    .append(" retained turns, oldest to newest):\n");
            if (selectedTurns.isEmpty()) context.append("(none)\n");
            for (int index = 0; index < selectedTurns.size(); index++) {
                var turn = selectedTurns.get(index);
                context.append(index + 1).append(". User: ").append(limit(turn.question(), 500))
                        .append("\n   Assistant: ").append(limit(turn.answer(), 1000)).append('\n');
            }
        }
        if (!documentContext.isEmpty()) {
            if (!context.isEmpty()) context.append('\n');
            context.append("Document evidence status: ").append(evidenceStatus.name())
                    .append(". Distinguish supported facts from missing facts.\n");
            context.append("Document passages:\n").append(documentContext);
            if (identityAssessment.status() == ChatCompletionClient.IdentityStatus.SAME_ENTITY) {
                context.append("\nCross-document identity check: original passages support the same entity. "
                        + "Summarize only supported facts. If nonessential values conflict across documents, "
                        + "attribute each value to its source or omit it; do not force a single value.\n");
            }
        }
        return new PreparedAnswer(model, request.question(), context.toString(), sources,
                documentEvidenceRequired, identityClarificationAnswer,
                !candidateSearchFailures.isEmpty());
    }

    private void saveConversationTurn(ChatRequest request, Long userId, String answer,
            Consumer<Map<String, Object>> onProgress) {
        if (userId == null) return;
        onProgress.accept(Map.of("step", "saving_conversation",
                "message", "Saving the completed turn to conversation history"));
        history.append(userId, request.conversationId(), request.question(), answer);
        onProgress.accept(Map.of("step", "conversation_saved", "message", "Conversation turn saved"));
    }

    private List<DocumentProfileHit> mergeProfiles(List<DocumentProfileHit> priority,
            List<DocumentProfileHit> additional, int limit) {
        Map<String, DocumentProfileHit> merged = new LinkedHashMap<>();
        for (DocumentProfileHit profile : priority) merged.putIfAbsent(profile.documentId(), profile);
        for (DocumentProfileHit profile : additional) merged.putIfAbsent(profile.documentId(), profile);
        return merged.values().stream().limit(Math.max(1, Math.min(20, limit))).toList();
    }

    /** 重写查询若丢失用户明确写出的 Metadata 值，将其补回证据检索查询。 */
    private String preserveExplicitMetadataTerms(String query, String originalQuestion,
            Map<String, String> metadataFilters) {
        StringBuilder result = new StringBuilder(query);
        metadataFilters.values().stream().filter(value -> originalQuestion.contains(value)
                && !query.toLowerCase(java.util.Locale.ROOT).contains(value.toLowerCase(java.util.Locale.ROOT)))
                .distinct().limit(8).forEach(value -> result.append(' ').append(value));
        return result.length() <= 500 ? result.toString() : result.substring(0, 500);
    }

    /**
     * 从原问题、独立检索问题和已筛选的用户历史提取精确召回词。
     * 中文连续文本生成有限长度的连续子串，英文标识保留连续词组；实际是否命中由 ES 中已有 Metadata 决定，
     * 不根据某个姓名、问题句式或候选词本身断言文档相关。
     */
    private Map<String, List<String>> metadataLookupTerms(String originalQuestion, String retrievalQuestion,
            List<ConversationHistoryService.Turn> selectedTurns, Map<String, String> routeFilters) {
        Map<String, java.util.LinkedHashSet<String>> terms = new LinkedHashMap<>();
        for (String field : List.of("entity_names", "title", "keywords")) {
            if (metadataFieldRegistry.isFilterable(field)) terms.put(field, new java.util.LinkedHashSet<>());
        }
        routeFilters.forEach((field, value) -> {
            if (terms.containsKey(field)) addTerm(terms.get(field), value);
        });
        List<String> texts = new ArrayList<>();
        texts.add(originalQuestion);
        if (retrievalQuestion != null && !retrievalQuestion.equals(originalQuestion)) texts.add(retrievalQuestion);
        // 仅从用户历史问题补充检索词，不把先前助手生成的结论当作实体事实。
        selectedTurns.forEach(turn -> texts.add(turn.question()));
        for (String text : texts) {
            if (text == null || text.isBlank()) continue;
            java.util.regex.Matcher quoted = java.util.regex.Pattern
                    .compile("[\\\"'“”‘’]([^\\\"'“”‘’]{2,100})[\\\"'“”‘’]").matcher(text);
            while (quoted.find()) addToAll(terms, quoted.group(1));
            java.util.regex.Matcher latin = java.util.regex.Pattern
                    .compile("[A-Za-z0-9][A-Za-z0-9._:/-]*(?:\\s+[A-Za-z0-9][A-Za-z0-9._:/-]*){0,3}")
                    .matcher(text);
            while (latin.find()) {
                String[] words = latin.group().trim().split("\\s+");
                for (int window = 1; window <= Math.min(4, words.length); window++) {
                    for (int start = 0; start + window <= words.length; start++) {
                        addToAll(terms, String.join(" ", java.util.Arrays.copyOfRange(words, start,
                                start + window)));
                    }
                }
            }
            java.util.regex.Matcher han = java.util.regex.Pattern
                    .compile("[\\p{IsHan}]{2,}").matcher(text);
            while (han.find()) {
                String run = han.group();
                int max = Math.min(12, run.length());
                for (int length = max; length >= 2; length--) {
                    for (int start = 0; start + length <= run.length(); start++) {
                        String candidate = run.substring(start, start + length);
                        addToAll(terms, candidate);
                        if (termCount(terms) >= 160) break;
                    }
                    if (termCount(terms) >= 160) break;
                }
            }
            if (termCount(terms) >= 160) break;
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        terms.forEach((field, values) -> {
            if (!values.isEmpty()) result.put(field, values.stream().limit(160).toList());
        });
        return Map.copyOf(result);
    }

    private void addToAll(Map<String, java.util.LinkedHashSet<String>> terms, String value) {
        terms.values().forEach(values -> addTerm(values, value));
    }

    private void addTerm(java.util.Set<String> target, String value) {
        if (value != null && value.length() >= 2 && value.length() <= 128 && !value.isBlank())
            target.add(value.trim());
    }

    private int termCount(Map<String, java.util.LinkedHashSet<String>> terms) {
        return terms.values().stream().mapToInt(java.util.Set::size).sum();
    }

    private String limit(String text, int maxLength) {
        if (text == null) return "";
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private String safeLogValue(Object value, int maxLength) {
        if (value == null) return "-";
        String normalized = String.valueOf(value).replaceAll("[\\r\\n\\t]", " ").trim();
        return normalized.isEmpty() ? "-" : limit(normalized, maxLength);
    }

    /** 在已选文档范围内执行混合检索；扩展时只增加每份文档的候选数量。 */
    private List<ChunkSearchHit> searchSelectedDocuments(String query, List<DocumentProfileHit> profiles,
            int size, Map<String, String> metadataFilters) {
        if (profiles.isEmpty()) return List.of();
        ChunkSearchService.AnswerSearchSession answerSearch = search.answerSearchSession(query);
        List<List<ChunkSearchHit>> perDocument = new ArrayList<>();
        for (DocumentProfileHit profile : profiles) {
            perDocument.add(answerSearch.search(new ChunkSearchRequest(query, profile.documentId(),
                    profile.documentVersion(), 0, size, metadataFilters)));
        }
        List<ChunkSearchHit> merged = new ArrayList<>();
        for (int position = 0; position < size && merged.size() < size * 2; position++) {
            for (List<ChunkSearchHit> hits : perDocument) {
                if (position < hits.size() && merged.size() < size * 2) merged.add(hits.get(position));
            }
        }
        return List.copyOf(merged);
    }

    private List<DocumentProfileHit> searchProfiles(String query, int size, String documentId,
            Map<String, String> metadataFilters) {
        int boundedSize = Math.max(1, Math.min(20, size));
        return metadataFilters.isEmpty()
                ? (documentId == null ? profileSearch.searchDocumentProfiles(query, boundedSize)
                        : profileSearch.searchDocumentProfiles(query, boundedSize, documentId))
                : profileSearch.searchDocumentProfiles(query, boundedSize, documentId, metadataFilters);
    }

    private List<DocumentProfileHit> searchCandidatePath(String path,
            java.util.function.Supplier<List<DocumentProfileHit>> searchPath, List<String> failures,
            Consumer<Map<String, Object>> onProgress) {
        try {
            List<DocumentProfileHit> result = searchPath.get();
            return result == null ? List.of() : result;
        } catch (RuntimeException exception) {
            failures.add(path);
            logger.error("Document candidate retrieval path failed: path={}, exceptionType={}", path,
                    exception.getClass().getSimpleName(), exception);
            onProgress.accept(Map.of("step", "document_candidate_search_failed",
                    "message", "A document candidate retrieval path failed", "path", path,
                    "exceptionType", exception.getClass().getSimpleName()));
            return List.of();
        }
    }

    private long selectionLimit() {
        return Math.max(1, Math.min(20, documentSelectionLimit));
    }

    private int profileCandidateLimit() {
        return Math.max(1, Math.min(20, documentProfileCandidates));
    }

    private String chunkKey(ChunkSearchHit hit) {
        return hit.documentId() + ":" + hit.ingestionId() + ":" + hit.chunkIndex();
    }

    private String noDocumentEvidenceAnswer(String question) {
        boolean chinese = question.codePoints().anyMatch(codePoint ->
                Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
        return chinese
                ? "我在已上传的文档中没有找到能够支持回答的内容，因此无法基于文档回答。"
                : "I could not find supporting information in the uploaded documents, so I cannot answer from them.";
    }

    private String retrievalFailedAnswer(String question) {
        boolean chinese = question.codePoints().anyMatch(codePoint ->
                Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
        return chinese
                ? "本次检索遇到问题，暂时无法核实相关资料，请稍后重试。"
                : "Document retrieval failed, so I could not verify the information. Please try again later.";
    }

    private ChatCompletionClient.CrossDocumentIdentityAssessment identityAssessment(
            List<ChatCompletionClient.SourceJudgment> judgments) {
        if (judgments == null || judgments.isEmpty() || judgments.get(0).identityAssessment() == null)
            return ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable();
        return judgments.get(0).identityAssessment();
    }

    private boolean requiresCrossDocumentIdentityAssessment(ChatRoutingDecision decision, String explicitDocumentId,
            List<String> selectedDocumentIds) {
        return decision.crossDocumentIdentityRequired() && explicitDocumentId == null
                && selectedDocumentIds.stream().distinct().limit(2).count() > 1;
    }

    private String clarificationForIdentity(ChatCompletionClient.CrossDocumentIdentityAssessment assessment) {
        if (assessment == null || !assessment.requiresClarification()) return null;
        if (!assessment.clarificationQuestion().isBlank()
                && !assessment.clarificationEvidenceRefs().isEmpty()) return assessment.clarificationQuestion();
        return assessment.status() == ChatCompletionClient.IdentityStatus.DIFFERENT_ENTITIES
                ? "检索到的原文支持多个不同身份。请补充你要了解的那一位所属组织、项目经历或时间范围等区分线索。"
                : "现有原文证据不足以确认这些材料是否描述同一对象。请补充所属组织、项目经历或时间范围等区分线索。";
    }

    private void emitIdentityAssessment(ChatCompletionClient.CrossDocumentIdentityAssessment assessment,
            List<DocumentProfileHit> profiles, List<ChunkSearchHit> chunks,
            Consumer<Map<String, Object>> onProgress) {
        List<Map<String, Object>> groups = assessment.groups().stream().map(group -> Map.<String, Object>of(
                "documentIds", group.documentIds(), "evidenceRefs", group.evidenceRefs())).toList();
        onProgress.accept(Map.of("step", "identity_assessment", "message",
                "Assessed cross-document identity from original passages",
                "status", assessment.status().name(), "candidateDocumentCount", profiles.size(),
                "candidateChunkCount", chunks.size(), "groups", groups,
                "unresolvedDocumentIds", assessment.unresolvedDocumentIds()));
    }

    private void emitChunkCandidateCounts(String phase, List<String> selectedDocumentIds,
            List<ChunkSearchHit> candidates, Consumer<Map<String, Object>> onProgress) {
        Map<String, Long> counts = new LinkedHashMap<>();
        selectedDocumentIds.forEach(id -> counts.put(id, 0L));
        candidates.stream().collect(java.util.stream.Collectors.groupingBy(ChunkSearchHit::documentId,
                LinkedHashMap::new, java.util.stream.Collectors.counting())).forEach(counts::put);
        onProgress.accept(Map.of("step", "chunk_candidates_by_document", "message",
                "Counted retrieved passages per selected document", "phase", phase,
                "candidateDocumentCount", selectedDocumentIds.size(), "candidateChunkCount", candidates.size(),
                "perDocumentChunkCounts", counts,
                "documentsWithoutChunks", counts.entrySet().stream().filter(entry -> entry.getValue() == 0)
                        .map(Map.Entry::getKey).toList()));
    }

    private record PreparedAnswer(ResolvedModel model, String question, String context,
            List<ChunkSearchHit> sources, boolean documentEvidenceRequired, String clarificationAnswer,
            boolean retrievalFailed) {}

    private final class TraceRun {
        private final Long userId;
        private final ChatRequest request;
        private final Consumer<Map<String, Object>> downstream;
        private final String requestId = UUID.randomUUID().toString();
        private final String startedAt = Instant.now().toString();
        private final long startNanos = System.nanoTime();
        private long previousNanos = startNanos;
        private final String previousRequestId = MDC.get("requestId");
        private String currentStep = "started";
        private final List<Map<String, Object>> steps = new ArrayList<>();

        private TraceRun(Long userId, ChatRequest request, Consumer<Map<String, Object>> downstream) {
            this.userId = userId;
            this.request = request;
            this.downstream = downstream;
            MDC.put("requestId", requestId);
        }

        private void emit(Map<String, Object> event) {
            long now = System.nanoTime();
            Map<String, Object> step = new LinkedHashMap<>(event);
            step.put("requestId", requestId);
            step.put("elapsedMs", (now - startNanos) / 1_000_000);
            step.put("durationMs", (now - previousNanos) / 1_000_000);
            previousNanos = now;
            Map<String, Object> snapshot = Map.copyOf(step);
            currentStep = String.valueOf(snapshot.get("step"));
            steps.add(snapshot);
            logger.info("Chat progress: requestId={}, step={}, elapsedMs={}, durationMs={}, route={}, "
                            + "provisionalRoute={}, mode={}, modelPurpose={}, provider={}, modelId={}, "
                            + "reason={}, decisionSummary={}, "
                            + "summarySearchEnabled={}, hasRetrievalQuery={}, retrievalQueryLength={}, "
                            + "turnCount={}, totalTurns={}, candidateCount={}, candidateLimit={}, "
                            + "summaryCandidateCount={}, metadataCandidateCount={}, mergedCandidateCount={}, "
                            + "selectedCount={}, "
                            + "sourceCount={}, evidenceStatus={}, documentEvidenceRequired={}, "
                            + "expansionCount={}, queryLength={}, "
                            + "metadataFilterFields={}, documentIds={}, chunkRefs={}, answerLength={}",
                    requestId, currentStep, snapshot.get("elapsedMs"), snapshot.get("durationMs"),
                    snapshot.getOrDefault("route", "-"),
                    snapshot.getOrDefault("provisionalRoute", "-"),
                    request == null ? "AUTO" : request.mode() == null ? "AUTO" : request.mode().name(),
                    snapshot.getOrDefault("purpose", "-"), snapshot.getOrDefault("provider", "-"),
                    snapshot.getOrDefault("modelId", "-"),
                    safeLogValue(snapshot.get("reason"), 180), decisionSummary(snapshot),
                    snapshot.getOrDefault("summarySearchEnabled", "-"),
                    snapshot.getOrDefault("hasRetrievalQuery", "-"),
                    snapshot.getOrDefault("retrievalQueryLength", "-"),
                    snapshot.getOrDefault("turnCount", "-"),
                    snapshot.getOrDefault("totalTurns", "-"), snapshot.getOrDefault("candidateCount", "-"),
                    snapshot.getOrDefault("candidateLimit", "-"),
                    snapshot.getOrDefault("summaryCandidateCount", "-"),
                    snapshot.getOrDefault("metadataCandidateCount", "-"),
                    snapshot.getOrDefault("mergedCandidateCount", "-"),
                    snapshot.getOrDefault("selectedCount", "-"), snapshot.getOrDefault("sourceCount", "-"),
                    snapshot.getOrDefault("sufficiency", "-"),
                    snapshot.getOrDefault("documentEvidenceRequired", "-"),
                    snapshot.getOrDefault("expansionCount", "-"),
                    snapshot.containsKey("query") ? String.valueOf(snapshot.get("query")).length() : "-",
                    snapshot.getOrDefault("metadataFilterFields", List.of()),
                    traceDocumentIds(snapshot), traceChunkRefs(snapshot),
                    snapshot.getOrDefault("answerLength", "-"));
            downstream.accept(snapshot);
        }

        private void save(String status, String error) {
            if (request == null) return;
            if (userId != null) {
                currentStep = "saving_trace";
                previousNanos = System.nanoTime();
                logger.info("Chat trace save started: requestId={}, status={}", requestId, status);
                traces.save(userId, request.conversationId(), new ChatTraceService.Trace(requestId,
                        request.question(), status, startedAt, Instant.now().toString(), steps, error));
                logger.info("Chat trace saved: requestId={}, status={}, stepCount={}",
                        requestId, status, steps.size());
            }
            logger.info("Chat request finished: requestId={}, status={}, elapsedMs={}, stepCount={}",
                    requestId, status, (System.nanoTime() - startNanos) / 1_000_000, steps.size());
        }

        private void saveFailure(RuntimeException failure) {
            String message = failure.getMessage();
            if (message != null) {
                message = message.replaceAll("[\\r\\n\\t]", " ");
                if (message.length() > 180) message = message.substring(0, 180);
            }
            long now = System.nanoTime();
            if (failure instanceof EmbeddingException) {
                // EmbeddingService 已输出脱敏异常链；不把底层 HTTP/TLS 异常消息和请求地址重复写入日志。
                logger.error("Chat request failed: requestId={}, step={}, stageDurationMs={}, elapsedMs={}, "
                                + "exceptionType={}, rootCauseType={}, message={}",
                        requestId, currentStep, (now - previousNanos) / 1_000_000,
                        (now - startNanos) / 1_000_000,
                        failure.getClass().getSimpleName(), rootCauseType(failure),
                        message == null ? "-" : message);
            } else {
                logger.error("Chat request failed: requestId={}, step={}, stageDurationMs={}, elapsedMs={}, "
                                + "exceptionType={}, rootCauseType={}, message={}",
                        requestId, currentStep, (now - previousNanos) / 1_000_000,
                        (now - startNanos) / 1_000_000,
                        failure.getClass().getSimpleName(), rootCauseType(failure),
                        message == null ? "-" : message, failure);
            }
            try {
                save("FAILED", failure.getMessage());
            } catch (RuntimeException saveError) {
                logger.error("Could not save failed chat trace: requestId={}, exceptionType={}",
                        requestId, saveError.getClass().getSimpleName());
                failure.addSuppressed(saveError);
            }
        }

        private List<String> traceDocumentIds(Map<String, Object> snapshot) {
            java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
            Object scope = snapshot.get("documentScope");
            if (scope instanceof List<?> values) values.stream().filter(String.class::isInstance)
                    .map(String.class::cast).forEach(ids::add);
            addIds(snapshot.get("candidates"), ids);
            addIds(snapshot.get("decisions"), ids);
            return ids.stream().limit(10).toList();
        }

        private void addIds(Object value, java.util.Set<String> ids) {
            if (!(value instanceof List<?> values)) return;
            for (Object item : values) {
                if (item instanceof Map<?, ?> fields && fields.get("documentId") instanceof String id) ids.add(id);
            }
        }

        private List<String> decisionSummary(Map<String, Object> snapshot) {
            Object raw = snapshot.get("decisions");
            if (!(raw instanceof List<?> decisions)) return List.of();
            return decisions.stream().filter(Map.class::isInstance).map(Map.class::cast).limit(8)
                    .map(fields -> (Boolean.TRUE.equals(fields.get("accepted")) ? "accepted: " : "rejected: ")
                            + safeLogValue(fields.get("reason"), 120)).toList();
        }

        private String rootCauseType(Throwable failure) {
            Throwable root = failure;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            return root.getClass().getSimpleName();
        }

        private void clearRequestContext() {
            if (previousRequestId == null) MDC.remove("requestId");
            else MDC.put("requestId", previousRequestId);
        }

        private List<String> traceChunkRefs(Map<String, Object> snapshot) {
            Object raw = snapshot.get("candidates");
            List<?> values;
            if (raw instanceof List<?> candidates) values = candidates;
            else if (snapshot.get("decisions") instanceof List<?> decisions) values = decisions;
            else return List.of();
            List<String> refs = new ArrayList<>();
            for (Object item : values) {
                if (item instanceof Map<?, ?> fields && fields.get("chunkIndex") != null) {
                    refs.add(String.valueOf(fields.get("documentId")) + ":"
                            + String.valueOf(fields.get("chunkIndex")));
                }
            }
            return refs.stream().limit(20).toList();
        }
    }
}
