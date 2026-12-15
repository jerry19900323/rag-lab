package com.example.raglab.application;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.time.Instant;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    private final RagSearchExecutors searchExecutors;
    private final DocumentScopeService documentScopes;

    @Value("${rag.chat.default-top-k:5}")
    private int defaultTopK = 5;
    @Value("${rag.chat.document-profile-candidates:5}")
    private int documentProfileCandidates = 5;
    @Value("${rag.chat.document-selection-limit:3}")
    private int documentSelectionLimit = 3;
    @Value("${rag.chat.retrieval-expansion-enabled:true}")
    private boolean retrievalExpansionEnabled = true;
    @Value("${rag.chat.retrieval-expansion-max:1}")
    private int retrievalExpansionMax = 1;
    @Value("${rag.evidence.mode:REVIEWED}")
    private String evidenceModeSetting = "REVIEWED";

    @org.springframework.beans.factory.annotation.Autowired
    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch, MetadataFieldRegistry metadataFieldRegistry,
            RagSearchExecutors searchExecutors, DocumentScopeService documentScopes) {
        this.search = search;
        this.models = models;
        this.completion = completion;
        this.history = history;
        this.documents = documents;
        this.traces = traces;
        this.profileSearch = profileSearch;
        this.metadataFieldRegistry = metadataFieldRegistry;
        this.searchExecutors = searchExecutors;
        this.documentScopes = documentScopes;
    }

    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch, MetadataFieldRegistry metadataFieldRegistry,
            RagSearchExecutors searchExecutors) {
        this(search, models, completion, history, documents, traces, profileSearch,
                metadataFieldRegistry, searchExecutors, null);
    }

    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch, MetadataFieldRegistry metadataFieldRegistry) {
        this(search, models, completion, history, documents, traces, profileSearch, metadataFieldRegistry,
                RagSearchExecutors.directForTests());
    }

    public ChatService(ChunkSearchService search, ModelSelectionResolver models,
            ChatCompletionClient completion, ConversationHistoryService history,
            DocumentMetadataQuery documents, ChatTraceService traces,
            ElasticsearchChunkSearch profileSearch) {
        this(search, models, completion, history, documents, traces, profileSearch,
                MetadataFieldRegistry.defaults());
    }

    public ChatResponse ask(ChatRequest request) { return ask(request, null); }

    /** Runs scope validation before a streaming response commits HTTP 200. */
    public void validateScope(ChatRequest request) {
        validateScope(request, null);
    }

    public void validateScope(ChatRequest request, Long userId) {
        if (request == null) throw new IllegalArgumentException("Chat request is required");
        if (documentScopes != null)
            resolveScope(userId, request);
    }

    private List<String> resolveScope(Long userId, ChatRequest request) {
        return userId == null
                ? documentScopes.resolve(request.knowledgeBaseId(), request.documentId(), request.documentIds())
                : documentScopes.resolve(userId, request.knowledgeBaseId(), request.documentId(),
                        request.documentIds());
    }

    /** Runs the same preparation and ranking path as chat, without history or answer generation. */
    public SearchTestResult testSearch(SearchTestRequest test) {
        return testSearch(test, null);
    }

    public SearchTestResult testSearch(SearchTestRequest test, Long userId) {
        if (test == null) throw new IllegalArgumentException("Search test request is required");
        ChatRequest request = new ChatRequest(test.question(), test.documentId(), test.topK(),
                null, null, ChatMode.DOCUMENT, null, test.knowledgeBaseId(), test.documentIds());
        SearchTestCollector collector = new SearchTestCollector();
        PreparedAnswer ignored = prepare(request, userId, collector.stages::add, collector, test.assessEvidence());
        String outcome = collector.technicalFailure && collector.candidates.isEmpty() ? "TECHNICAL_FAILURE"
                : collector.candidates.isEmpty() ? "NO_MATCH"
                : test.assessEvidence() && collector.evidenceMode == EvidenceProcessingMode.REVIEWED
                        && collector.sources.isEmpty() ? "EVIDENCE_NOT_ACCEPTED"
                : "MATCHED";
        return new SearchTestResult(test.question(), collector.retrievalQuestion,
                !test.question().equals(collector.retrievalQuestion), test.knowledgeBaseId(),
                collector.scopeIds, test.assessEvidence() && collector.assessmentExecuted,
                collector.assessmentExecuted ? collector.evidenceStatus.name() : "NOT_EXECUTED",
                collector.expansionCount, outcome, List.copyOf(collector.stages),
                List.copyOf(collector.selectedProfiles),
                collector.session == null ? List.of() : collector.session.rankings(),
                List.copyOf(collector.candidates), List.copyOf(collector.sources));
    }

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
                run.emit(Map.of("step", "final_answer_model_call", "mode",
                        prepared.directEvidence() ? "DIRECT" : "REVIEWED", "callCount", 1,
                        "modelId", prepared.model().modelId()));
            }
            long answerStarted = System.nanoTime();
            String answer = prepared.clarificationAnswer() != null ? prepared.clarificationAnswer()
                    : answerWithheld && prepared.retrievalFailed() ? retrievalFailedAnswer(request.question())
                    : answerWithheld ? noDocumentEvidenceAnswer(request.question())
                    : completeAnswer(prepared, request);
            Map<String, Object> answerEvent = new LinkedHashMap<>();
            answerEvent.put("step", "answer_generated");
            answerEvent.put("message", "Answer generated");
            answerEvent.put("answerLength", answer.length());
            if (!answerWithheld && prepared.clarificationAnswer() == null)
                answerEvent.put("durationMs", elapsedMs(answerStarted));
            run.emit(answerEvent);
            emitCitationMapping(answer, prepared.sources(), run::emit,
                    prepared.directEvidence() ? EvidenceProcessingMode.DIRECT : EvidenceProcessingMode.REVIEWED,
                    prepared.vectorFallbackReferences());
            saveConversationTurn(request, userId, answer, prepared.sources(), run::emit);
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
                saveConversationTurn(request, userId, clarification, prepared.sources(), run::emit);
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
                saveConversationTurn(request, userId, answerText, prepared.sources(), run::emit);
                run.save("COMPLETED", null);
                return;
            }
            run.emit(Map.of("step", "generating", "message", "Generating answer",
                    "sourceCount", prepared.sources().size()));
            run.emit(Map.of("step", "final_answer_model_call", "mode",
                    prepared.directEvidence() ? "DIRECT" : "REVIEWED", "callCount", 1,
                    "modelId", prepared.model().modelId()));
            StringBuilder answer = new StringBuilder();
            long answerStarted = System.nanoTime();
            streamAnswer(prepared, request, token -> {
                        answer.append(token);
                        onToken.accept(token);
                    });
            Map<String, Object> answerEvent = new LinkedHashMap<>();
            answerEvent.put("step", "answer_generated");
            answerEvent.put("message", "Answer generated");
            answerEvent.put("answerLength", answer.length());
            answerEvent.put("durationMs", elapsedMs(answerStarted));
            run.emit(answerEvent);
            emitCitationMapping(answer.toString(), prepared.sources(), run::emit,
                    prepared.directEvidence() ? EvidenceProcessingMode.DIRECT : EvidenceProcessingMode.REVIEWED,
                    prepared.vectorFallbackReferences());
            saveConversationTurn(request, userId, answer.toString(), prepared.sources(), run::emit);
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
        return prepare(request, userId, onProgress, null, true);
    }

    private PreparedAnswer prepare(ChatRequest request, Long userId,
            Consumer<Map<String, Object>> onProgress, SearchTestCollector collector, boolean assessEvidence) {
        if (request == null) throw new IllegalArgumentException("Chat request is required");
        EvidenceProcessingMode evidenceMode = EvidenceProcessingMode.parse(evidenceModeSetting);
        if (collector != null) collector.evidenceMode = evidenceMode;
        onProgress.accept(Map.of("step", "evidence_mode", "mode", evidenceMode.name(),
                "message", evidenceMode == EvidenceProcessingMode.DIRECT
                        ? "Independent evidence review is disabled by configuration"
                        : "Independent evidence review is enabled"));
        int topK = request.topK() == null ? defaultTopK : request.topK();
        if (topK < 1 || topK > 10)
            throw new IllegalArgumentException("rag.chat.default-top-k must be between 1 and 10");
        List<String> scopeIds = documentScopes == null ? null : resolveScope(userId, request);
        logger.info("Chat document scope resolved: requestId={}, hasDocumentId={}, documentIdsCount={}, "
                        + "hasKnowledgeBaseId={}, resolvedDocumentCount={}",
                MDC.get("requestId"), request.documentId() != null,
                request.documentIds() == null ? -1 : request.documentIds().size(),
                request.knowledgeBaseId() != null, scopeIds == null ? -1 : scopeIds.size());
        if (collector != null) collector.scopeIds = scopeIds;
        if (collector != null || scopeIds != null)
            onProgress.accept(Map.of("step", "scope_resolved", "message", "Resolved document scope",
                    "scopeType", request.knowledgeBaseId() != null ? "KNOWLEDGE_BASE"
                            : request.documentIds() != null || request.documentId() != null ? "DOCUMENTS" : "ALL",
                    "documentCount", scopeIds == null ? -1 : scopeIds.size()));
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
        List<ConversationHistoryService.Turn> turns = userId == null || collector != null ? List.of()
                : history.recent(userId, request.conversationId());
        if (userId != null && documentScopes != null)
            turns = turns.stream().filter(turn -> documentScopes.canReuseTurn(userId, turn)).toList();
        long totalTurns = userId != null && documentScopes == null
                ? history.totalTurns(userId, request.conversationId()) : turns.size();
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
        long routeStarted = System.nanoTime();
        ChatRoutingDecision decision = completion.route(routingModel, request.question(), turns);
        long routeDurationMs = elapsedMs(routeStarted);
        String retrievalQuestion = decision.searchQuery() != null && !decision.searchQuery().isBlank()
                ? decision.searchQuery() : request.question();
        if (collector != null) collector.retrievalQuestion = retrievalQuestion;
        if (collector != null) onProgress.accept(Map.of("step", "retrieval_question",
                "originalQuestion", request.question(), "retrievalQuestion", retrievalQuestion,
                "rewritten", !request.question().equals(retrievalQuestion)));
        Map<String, Object> routeEvent = new LinkedHashMap<>();
        routeEvent.put("step", "route_decided");
        routeEvent.put("message", "Initial route decision completed");
        routeEvent.put("provisionalRoute", decision.route().name());
        routeEvent.put("reason", safeLogValue(decision.reason(), 180));
        routeEvent.put("knowledgeBaseSearchIntent", decision.knowledgeBaseSearchIntent().name());
        routeEvent.put("crossDocumentIdentityRequired", decision.crossDocumentIdentityRequired());
        routeEvent.put("hasRetrievalQuery", decision.searchQuery() != null && !decision.searchQuery().isBlank());
        routeEvent.put("retrievalQueryLength", retrievalQuestion.length());
        routeEvent.put("historyCount", turns.size());
        routeEvent.put("routingModelPurpose", routingModel.usageType().name());
        routeEvent.put("durationMs", routeDurationMs);
        onProgress.accept(routeEvent);
        boolean useHistoryAsEvidence = decision.route().usesHistory()
                || decision.route() == ChatRoute.UNCERTAIN;
        if (!turns.isEmpty() && useHistoryAsEvidence) {
            onProgress.accept(Map.of("step", "history_assessing", "message",
                    "Selecting supplemental history relevant to the resolved question",
                    "turnCount", turns.size()));
        }
        List<ChatCompletionClient.HistoryJudgment> historyJudgments = turns.isEmpty() || !useHistoryAsEvidence
                ? List.of()
                : completion.assessHistory(routingModel, retrievalQuestion, turns);
        List<ConversationHistoryService.Turn> selectedTurns = historyJudgments.stream()
                .filter(ChatCompletionClient.HistoryJudgment::accepted)
                .map(ChatCompletionClient.HistoryJudgment::turn).toList();
        List<ConversationHistoryService.Turn> contextualTurns = decision.route() == ChatRoute.DOCUMENT
                ? turns.subList(Math.max(0, turns.size() - 3), turns.size()) : List.of();
        if (!turns.isEmpty()) {
            onProgress.accept(Map.of("step", "history_selected", "message", "Selected relevant history",
                    "turnCount", selectedTurns.size(),
                    "contextTurnCount", contextualTurns.size(),
                    "selectionReason", useHistoryAsEvidence ? "ROUTE_USES_HISTORY"
                            : contextualTurns.isEmpty() ? "ROUTE_OMITS_HISTORY" : "DOCUMENT_CONTEXT_ONLY",
                    "decisions", historyJudgments.stream()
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
        String documentId = request.documentIds() == null ? request.documentId() : null;
        if (documentId == null && decision.documentHint() != null) {
            onProgress.accept(Map.of("step", "document_filter_started",
                    "message", "Checking an explicitly named filename"));
            List<DocumentSummary> matches = scopeIds == null
                    ? documents.findByExactFileName(decision.documentHint(), 2)
                    : documents.findByExactFileName(decision.documentHint(), 2, scopeIds);
            if (matches.size() == 1 && (scopeIds == null || scopeIds.contains(matches.get(0).documentId())))
                documentId = matches.get(0).documentId();
            onProgress.accept(Map.of("step", "document_filter", "message", "Checked document titles",
                    "hint", decision.documentHint(), "matchCount", matches.size(),
                    "applied", documentId != null));
        }
        List<String> selectedDocumentIds = List.of();
        List<DocumentProfileHit> selectedProfiles = List.of();
        Map<String, DocumentProfileHit> evidenceProfileCatalog = new LinkedHashMap<>();
        java.util.Set<String> exactMetadataCandidateIds = new java.util.LinkedHashSet<>();
        String identityClarificationAnswer = null;
        // 搜索意图与回答证据要求分开判断；缺失意图按 UNCERTAIN 兼容旧路由响应。
        boolean explicitNoDocumentSearch = request.mode() == ChatMode.CHAT;
        boolean explicitDocumentMode = request.mode() == ChatMode.DOCUMENT
                || request.mode() == ChatMode.HYBRID;
        boolean explicitDocumentOnly = request.mode() == ChatMode.DOCUMENT;
        boolean explicitDocumentScope = documentId != null || request.knowledgeBaseId() != null
                || request.documentIds() != null;
        // A selected HISTORY source is sufficient for history questions. A conflicting provisional KB intent
        // must not turn that user-authored evidence into a document-only requirement.
        boolean historyOnlyRoute = decision.route() == ChatRoute.HISTORY && !selectedTurns.isEmpty()
                && !decision.documentEvidenceRequired() && !explicitDocumentMode
                && !explicitDocumentScope && decision.documentHint() == null;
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
        ChunkSearchService.AnswerSearchSession chunkSearchSession = null;
        ChunkSearchService.GlobalRetrieval globalRetrieval = null;
        Map<String, String> globalVersions = Map.of();
        String evidenceQuery = null;
        if (shouldSearchChunks && scopeIds != null && !scopeIds.isEmpty()) {
            String boundedQuery = retrievalQuestion.substring(0, Math.min(500, retrievalQuestion.length()));
            evidenceQuery = preserveExplicitMetadataTerms(boundedQuery, request.question(), metadataFilters);
            Map<String, String> currentVersions = new LinkedHashMap<>();
            for (String scopedId : scopeIds) documents.findDocument(scopedId).ifPresent(document -> {
                if (document.currentIngestionId() != null)
                    currentVersions.put(scopedId, document.currentIngestionId());
            });
            if (!currentVersions.isEmpty()) {
                globalVersions = Map.copyOf(currentVersions);
                chunkSearchSession = search.answerSearchSession(evidenceQuery);
                globalRetrieval = chunkSearchSession.startGlobal(new ChunkSearchRequest(evidenceQuery,
                        null, null, 0, Math.min(10, topK * 2), Map.of(), scopeIds, currentVersions));
                onProgress.accept(Map.of("step", "global_retrieval_started", "documentCount",
                        currentVersions.size(), "queryEmbeddingSessionCreated", true));
            }
        }
        int expansionCount = 0;
        List<String> candidateSearchFailures = new ArrayList<>();
        if (shouldSearchSummaries && (scopeIds == null || !scopeIds.isEmpty())) {
            String candidateDocumentId = documentId;
            String profileQuery = retrievalQuestion.substring(0, Math.min(500, retrievalQuestion.length()));
            onProgress.accept(Map.of("step", "document_profile_search_started",
                    "message", "Searching document summaries", "queryLength", profileQuery.length(),
                    "candidateLimit", profileCandidateLimit(), "documentScoped", documentId != null,
                    "metadataFilterFields", List.copyOf(metadataFilters.keySet())));
            List<CandidateLookup> candidateLookups = new ArrayList<>();
            candidateLookups.add(new CandidateLookup("summary_rewritten_query",
                    () -> searchProfiles(profileQuery, profileCandidateLimit(), candidateDocumentId, Map.of(), scopeIds),
                    profileCandidateLimit()));
            if (!request.question().equals(retrievalQuestion)) {
                candidateLookups.add(new CandidateLookup("summary_original_query", () -> searchProfiles(
                        request.question().substring(0, Math.min(500, request.question().length())),
                        profileCandidateLimit(), candidateDocumentId, Map.of(), scopeIds), profileCandidateLimit()));
            }
            if (!metadataFilters.isEmpty()) candidateLookups.add(new CandidateLookup("metadata_route_filters",
                    () -> searchMetadata(profileCandidateLimit(), candidateDocumentId,
                            metadataFilters, scopeIds), profileCandidateLimit()));
            if (!metadataLookupTerms.isEmpty()) candidateLookups.add(new CandidateLookup(
                    "metadata_raw_question_terms", () -> searchMetadataTerms(
                            profileCandidateLimit(), candidateDocumentId, metadataLookupTerms, scopeIds),
                    profileCandidateLimit()));
            Map<String, List<DocumentProfileHit>> candidateResults = searchCandidatePaths(candidateLookups,
                    candidateSearchFailures, onProgress);
            if (collector != null && !candidateSearchFailures.isEmpty()) collector.technicalFailure = true;
            List<DocumentProfileHit> summaryProfiles = candidateResults.getOrDefault("summary_rewritten_query",
                    List.of());
            if (candidateResults.containsKey("summary_original_query"))
                summaryProfiles = mergeProfiles(summaryProfiles,
                        candidateResults.get("summary_original_query"), profileCandidateLimit());
            List<DocumentProfileHit> metadataProfiles = candidateResults.getOrDefault("metadata_route_filters",
                    List.of());
            List<DocumentProfileHit> metadataTermProfiles = candidateResults.getOrDefault(
                    "metadata_raw_question_terms", List.of());
            metadataProfiles.stream().map(DocumentProfileHit::documentId).forEach(exactMetadataCandidateIds::add);
            metadataTermProfiles.stream().map(DocumentProfileHit::documentId).forEach(exactMetadataCandidateIds::add);
            List<DocumentProfileHit> profiles = mergeProfiles(metadataTermProfiles,
                    mergeProfiles(metadataProfiles, summaryProfiles, profileCandidateLimit()), profileCandidateLimit());
            profiles.forEach(profile -> evidenceProfileCatalog.put(profile.documentId(), profile));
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
                List<CandidateLookup> expansionLookups = new ArrayList<>();
                expansionLookups.add(new CandidateLookup("summary_original_expansion",
                        () -> searchProfiles(fallbackQuery, expandedProfileSize, null, Map.of(), scopeIds),
                        expandedProfileSize));
                if (!metadataFilters.isEmpty()) expansionLookups.add(new CandidateLookup("metadata_route_expansion",
                        () -> searchMetadata(expandedProfileSize, null,
                                metadataFilters, scopeIds), expandedProfileSize));
                if (!metadataLookupTerms.isEmpty()) expansionLookups.add(new CandidateLookup(
                        "metadata_raw_terms_expansion", () -> searchMetadataTerms(
                                expandedProfileSize, null, metadataLookupTerms, scopeIds), expandedProfileSize));
                Map<String, List<DocumentProfileHit>> expandedCandidateResults = searchCandidatePaths(
                        expansionLookups, candidateSearchFailures, onProgress);
                List<DocumentProfileHit> expandedSummaryProfiles = expandedCandidateResults.getOrDefault(
                        "summary_original_expansion", List.of());
                List<DocumentProfileHit> expandedMetadataProfiles = expandedCandidateResults.getOrDefault(
                        "metadata_route_expansion", List.of());
                List<DocumentProfileHit> expandedMetadataTermProfiles = expandedCandidateResults.getOrDefault(
                        "metadata_raw_terms_expansion", List.of());
                expandedMetadataProfiles.stream().map(DocumentProfileHit::documentId)
                        .forEach(exactMetadataCandidateIds::add);
                expandedMetadataTermProfiles.stream().map(DocumentProfileHit::documentId)
                        .forEach(exactMetadataCandidateIds::add);
                profiles = mergeProfiles(expandedMetadataTermProfiles,
                        mergeProfiles(expandedMetadataProfiles, expandedSummaryProfiles, expandedProfileSize),
                        expandedProfileSize);
                profiles.forEach(profile -> evidenceProfileCatalog.put(profile.documentId(), profile));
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
                        "No matching document summaries; skipping document-scoped chunk search",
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
                List<ChatCompletionClient.DocumentJudgment> judgments;
                long documentSelectionStarted = System.nanoTime();
                try {
                    judgments = completion.assessDocuments(routingModel, retrievalQuestion, profiles);
                } catch (RuntimeException failure) {
                    candidateSearchFailures.add("document_selection");
                    onProgress.accept(Map.of("step", "document_selection_failed", "reason",
                            failure.getClass().getSimpleName(), "durationMs",
                            elapsedMs(documentSelectionStarted)));
                    judgments = List.of();
                }
                selectedProfiles = judgments.stream().filter(ChatCompletionClient.DocumentJudgment::accepted)
                        .map(ChatCompletionClient.DocumentJudgment::profile).limit(selectionLimit()).toList();
                selectedDocumentIds = selectedProfiles.stream().map(DocumentProfileHit::documentId).toList();
                onProgress.accept(Map.of("step", "document_selection", "message",
                        "Selected documents from summaries", "selectedCount", selectedDocumentIds.size(),
                        "fallback", false, "decisions", judgments.stream()
                                .map(judgment -> Map.of("documentId", judgment.profile().documentId(),
                                        "fileName", judgment.profile().fileName(), "accepted",
                                        judgment.accepted(), "reason", judgment.reason())).toList(),
                        "durationMs", elapsedMs(documentSelectionStarted)));
            }
        }
        if (shouldSearchSummaries && scopeIds != null && scopeIds.isEmpty())
            onProgress.accept(Map.of("step", "document_profile_search_skipped", "status", "NOT_EXECUTED",
                    "reason", "EMPTY_SCOPE"));
        List<ChunkSearchHit> sources = List.of();
        List<ChatCompletionClient.SourceJudgment> judgments = List.of();
        EvidenceSufficiency evidenceStatus = EvidenceSufficiency.INSUFFICIENT;
        boolean evidenceRecoveryUsed = false;
        int evidenceAssessmentCalls = 0;
        boolean crossDocumentIdentityRequired = evidenceMode == EvidenceProcessingMode.REVIEWED
                && requiresCrossDocumentIdentityAssessment(
                decision, documentId, selectedDocumentIds);
        if (evidenceMode == EvidenceProcessingMode.REVIEWED)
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
        String evidenceAssessmentQuestion = request.question();
        List<ChunkSearchHit> assessedCandidates = List.of();
        Set<String> vectorFallbackReferences = new LinkedHashSet<>();
        VectorRetrievalSettings vectorSettings = currentVectorRetrievalSettings();
        Map<String, Object> vectorFallbackTrace = initialVectorFallbackTrace(vectorSettings,
                !shouldSearchChunks ? "DOCUMENT_RETRIEVAL_NOT_REQUIRED"
                        : scopeIds != null && scopeIds.isEmpty() ? "EMPTY_AUTHORIZED_SCOPE"
                                : globalRetrieval == null && selectedDocumentIds.isEmpty()
                                        ? "NO_AUTHORIZED_CURRENT_VERSION_SCOPE" : "RETRIEVAL_NOT_EXECUTED");
        if (shouldSearchChunks && (!selectedDocumentIds.isEmpty() || globalRetrieval != null)) {
            String retrievalQuery = retrievalQuestion.substring(0, Math.min(500, retrievalQuestion.length()));
            if (evidenceQuery == null)
                evidenceQuery = preserveExplicitMetadataTerms(retrievalQuery, request.question(), metadataFilters);
            evidenceAssessmentQuestion = evidenceQuery.equals(request.question()) ? request.question()
                    : "Resolved question: " + evidenceQuery + "\nOriginal user question: " + request.question();
            if (chunkSearchSession == null) chunkSearchSession = search.answerSearchSession(evidenceQuery);
            if (collector != null) collector.session = chunkSearchSession;
            onProgress.accept(Map.of("step", "searching", "message", "Searching documents",
                    "queryLength", evidenceQuery.length(), "documentScope", selectedDocumentIds));
            boolean reuseGlobal = globalRetrieval != null && globalVersions.size() == 1
                    && selectedProfiles.size() == 1 && selectedProfiles.get(0).documentId().equals(
                            globalVersions.keySet().iterator().next())
                    && selectedProfiles.get(0).documentVersion().equals(
                            globalVersions.get(selectedProfiles.get(0).documentId()));
            List<ChunkSearchHit> candidates = reuseGlobal ? List.of() : searchSelectedDocuments(
                    evidenceQuery, selectedProfiles, topK, Map.of(), chunkSearchSession);
            List<ChunkSearchHit> globalLexical = globalRetrieval == null ? List.of()
                    : globalResults(globalRetrieval.lexical(), "global_keyword",
                            globalRetrieval, false, candidateSearchFailures, onProgress);
            List<ChunkSearchHit> globalVector = globalRetrieval == null ? List.of()
                    : !globalRetrieval.vectorConfigured() ? List.of()
                    : globalResults(globalRetrieval.semantic(), "global_vector",
                            globalRetrieval, true, candidateSearchFailures, onProgress);
            if (globalRetrieval != null && !globalRetrieval.vectorConfigured())
                onProgress.accept(channelTrace("global_vector", globalRetrieval.metric(true)));
            Map<String, Object> embeddingTrace = new LinkedHashMap<>();
            String embeddingStatus = safeEmbeddingStatus(chunkSearchSession);
            embeddingTrace.put("step", "query_embedding");
            embeddingTrace.put("status", embeddingStatus);
            embeddingTrace.put("modelId", chunkSearchSession.embeddingModelId());
            embeddingTrace.put("provider", chunkSearchSession.embeddingProvider());
            embeddingTrace.put("vectorDimensions", chunkSearchSession.embeddingDimensions());
            embeddingTrace.put("durationMs", chunkSearchSession.embeddingTaskDurationMs() < 0
                    ? null : chunkSearchSession.embeddingTaskDurationMs());
            embeddingTrace.put("queueWaitMs", chunkSearchSession.embeddingQueueWaitMs() < 0
                    ? null : chunkSearchSession.embeddingQueueWaitMs());
            embeddingTrace.put("embeddingCallCount", chunkSearchSession.embeddingCallCount());
            embeddingTrace.put("sharedRequestResult", globalRetrieval != null);
            embeddingTrace.put("reusedAcrossScopes", globalRetrieval != null && !selectedProfiles.isEmpty());
            embeddingTrace.put("degraded", embeddingStatus.equals("FAILED")
                    || embeddingStatus.equals("NOT_CONFIGURED"));
            embeddingTrace.put("reason", chunkSearchSession.embeddingFailureType() == null
                    ? embeddingStatus.equals("NOT_CONFIGURED") ? "NOT_CONFIGURED" : null
                    : chunkSearchSession.embeddingFailureType());
            embeddingTrace.values().removeIf(java.util.Objects::isNull);
            onProgress.accept(embeddingTrace);
            if (reuseGlobal && !candidateSearchFailures.contains("global_keyword")
                    && !candidateSearchFailures.contains("global_vector"))
                onProgress.accept(Map.of("step", "scoped_retrieval", "status", "REUSED_GLOBAL",
                        "documentId", selectedProfiles.get(0).documentId()));
            else if (reuseGlobal) candidates = searchSelectedDocuments(
                    evidenceQuery, selectedProfiles, topK, Map.of(), chunkSearchSession);
            if (globalRetrieval != null) {
                int beforeFusion = chunkSearchSession.rankings().stream()
                        .mapToInt(ranking -> ranking.lexical().size() + ranking.vector().size()).sum()
                        + globalLexical.size() + globalVector.size();
                long fusionStarted = System.nanoTime();
                candidates = chunkSearchSession.fuse(candidates, globalLexical, globalVector, topK * 2);
                List<String> originalSelection = selectedDocumentIds;
                Map<String, Object> fusionEvent = new LinkedHashMap<>();
                fusionEvent.put("step", "retrieval_fusion");
                fusionEvent.put("beforeCount", beforeFusion);
                fusionEvent.put("afterCount", candidates.size());
                fusionEvent.put("duplicatesRemoved", beforeFusion - candidates.size());
                fusionEvent.put("evidenceCandidateCount", candidates.size());
                fusionEvent.put("globalOutsideSelectedCount", candidates.stream()
                        .filter(hit -> !originalSelection.contains(hit.documentId())).count());
                fusionEvent.put("diagnostics", chunkSearchSession.fusionDiagnostics());
                fusionEvent.put("durationMs", elapsedMs(fusionStarted));
                onProgress.accept(fusionEvent);
            }
            List<ChunkSearchHit> normalFusedCandidates = candidates;
            VectorFallbackDecision fallbackDecision = evaluateVectorFallback(evidenceMode,
                    shouldSearchChunks, evidenceProfileCatalog.values(),
                    evidenceAssessmentQuestion, topK, globalRetrieval, globalVector, globalLexical,
                    chunkSearchSession, normalFusedCandidates);
            vectorFallbackTrace = fallbackDecision.trace();
            if (fallbackDecision.triggered()) {
                vectorFallbackReferences.addAll(fallbackDecision.references());
                candidates = fallbackDecision.candidates();
            }
            for (ChunkSearchService.ChannelMetric metric : chunkSearchSession.metrics())
                onProgress.accept(channelTrace(metric.channel(), metric));
            Set<String> tracedChannels = chunkSearchSession.metrics().stream()
                    .map(ChunkSearchService.ChannelMetric::channel)
                    .collect(java.util.stream.Collectors.toSet());
            if (!tracedChannels.contains("scoped_keyword"))
                onProgress.accept(skippedChannelTrace("scoped_keyword", selectedProfiles.isEmpty()
                        ? "NO_SELECTED_SCOPE_DOCUMENTS" : "GLOBAL_RESULT_REUSED"));
            if (!tracedChannels.contains("scoped_vector"))
                onProgress.accept(skippedChannelTrace("scoped_vector", selectedProfiles.isEmpty()
                        ? "NO_SELECTED_SCOPE_DOCUMENTS" : "GLOBAL_RESULT_REUSED"));
            if (globalRetrieval == null) {
                onProgress.accept(skippedChannelTrace("global_keyword", "NO_AUTHORIZED_CURRENT_VERSION_SCOPE"));
                onProgress.accept(skippedChannelTrace("global_vector", "NO_AUTHORIZED_CURRENT_VERSION_SCOPE"));
            }
            onProgress.accept(retrievalSummaryTrace(chunkSearchSession, globalRetrieval,
                    normalFusedCandidates, vectorFallbackTrace));
            if (collector != null) collector.candidates = candidates;
            candidateSearchFailures.addAll(chunkSearchSession.failures());
            emitChunkCandidateCounts("initial", selectedDocumentIds, candidates, onProgress);
            onProgress.accept(Map.of("step", "evidence_candidate_snapshot", "mode", evidenceMode.name(),
                    "candidateCount", candidates.size(), "fingerprint", candidateFingerprint(candidates),
                    "candidates", candidateSnapshot(candidates, vectorFallbackReferences)));
            onProgress.accept(Map.of("step", "retrieved", "message", "Found document candidates",
                    "candidateCount", candidates.size(), "candidates", candidates.stream()
                            .map(hit -> Map.of("documentId", hit.documentId(), "fileName", hit.fileName(),
                                    "chunkIndex", hit.chunkIndex(), "score", hit.score(),
                                    "rawEsScore", hit.score(), "scoreType", "ES_HIT_SCORE",
                                    "retrievalStatus", vectorFallbackReferences.contains(chunkKey(hit))
                                            ? "VECTOR_FALLBACK" : "NORMAL",
                                    "contentPreview", limit(hit.content(), 500)))
                            .toList()));
            if (evidenceMode == EvidenceProcessingMode.DIRECT) {
                EvidenceInputPolicy.Plan directPlan = EvidenceInputPolicy.prepare(evidenceAssessmentQuestion,
                        candidates);
                DirectSourceSelection selection = selectDirectSources(candidates, directPlan,
                        evidenceAssessmentQuestion, evidenceProfileCatalog.values());
                sources = selection.sources();
                assessedCandidates = candidates;
                evidenceStatus = EvidenceSufficiency.INSUFFICIENT;
                onProgress.accept(Map.of("step", "evidence_assessment_skipped", "mode", evidenceMode.name(),
                        "reason", "DIRECT_MODE", "evidenceModelCalls", 0));
                onProgress.accept(Map.of("step", "answer_context_sources", "mode", evidenceMode.name(),
                        "candidateCount", candidates.size(), "sourceCount", sources.size(),
                        "sources", directSourceTrace(sources, candidates, directPlan,
                                vectorFallbackReferences),
                        "excluded", selection.excluded(), "fingerprint", candidateFingerprint(candidates)));
                if (collector != null) {
                    collector.sources = sources;
                    collector.assessmentExecuted = false;
                    collector.evidenceMode = evidenceMode;
                }
            } else {
            List<DocumentProfileHit> evidenceDescriptions = crossDocumentIdentityRequired
                    ? selectedProfiles : List.copyOf(evidenceProfileCatalog.values());
            Map<String, String> selectedSummaries = evidenceDescriptions.stream().collect(
                    java.util.stream.Collectors.toMap(DocumentProfileHit::documentId,
                            profile -> limit(profile.summary(), 400) + "; "
                                    + profile.metadataDescription(), (left, right) -> left));
            if (!candidates.isEmpty()) {
                onProgress.accept(Map.of("step", "evidence_assessing", "message",
                        "Checking whether retrieved chunks support the question",
                        "candidateCount", candidates.size()));
            }
            EvidenceInputPolicy.Plan evidencePlan = EvidenceInputPolicy.prepare(
                    evidenceAssessmentQuestion, candidates);
            EvidenceObligations evidenceNeeds = EvidenceObligations.build(request.question(),
                    evidenceAssessmentQuestion, List.copyOf(evidenceProfileCatalog.values()),
                    decision.evidenceFacts());
            onProgress.accept(Map.of("step", "evidence_needs", "needs", evidenceNeeds.needs().stream()
                    .map(need -> Map.of("id", need.id(), "target", need.target(),
                            "fact", need.fact(), "open", need.open())).toList()));
            for (int index = 0; index < candidates.size(); index++) {
                ChunkSearchHit hit = candidates.get(index);
                EvidenceInputPolicy.Fragment fragment = evidencePlan.fragments().get(index);
                onProgress.accept(Map.ofEntries(Map.entry("step", "evidence_candidate_input"),
                        Map.entry("index", index + 1), Map.entry("documentId", hit.documentId()),
                        Map.entry("ingestionId", hit.ingestionId()), Map.entry("chunkIndex", hit.chunkIndex()),
                        Map.entry("originalLength", fragment.originalLength()),
                        Map.entry("inputLength", fragment.text().length()),
                        Map.entry("truncated", fragment.truncated()), Map.entry("strategy", fragment.strategy()),
                        Map.entry("association", fragment.association().name()),
                        Map.entry("targetInSource", fragment.targetInSource()),
                        Map.entry("targetInInput", fragment.targetInInput()),
                        Map.entry("targetsInInput", evidenceNeeds.needs().stream()
                                .map(EvidenceObligations.Need::target).filter(target -> !target.isBlank())
                                .distinct().filter(target -> EvidenceObligations.containsName(
                                        fragment.text(), target)).toList()),
                        Map.entry("ranges", fragment.ranges())));
            }
            if (assessEvidence && !candidates.isEmpty()) evidenceAssessmentCalls++;
            judgments = !assessEvidence || candidates.isEmpty() ? List.of()
                    : decision.evidenceFacts().isEmpty()
                            ? collector != null || crossDocumentIdentityRequired
                                    ? completion.assessSources(model, evidenceAssessmentQuestion, candidates,
                                            selectedSummaries, crossDocumentIdentityRequired)
                                    : completion.assessSources(model, evidenceAssessmentQuestion, candidates,
                                            selectedSummaries)
                            : completion.assessSources(model, evidenceAssessmentQuestion, candidates,
                            selectedSummaries, crossDocumentIdentityRequired, evidenceNeeds);
            judgments = normalizeJudgments(judgments, evidenceNeeds);
            if (collector != null) collector.assessmentExecuted = assessEvidence && !candidates.isEmpty();
            identityAssessment = identityAssessment(judgments);
            if (!judgments.isEmpty() && crossDocumentIdentityRequired)
                emitIdentityAssessment(identityAssessment, selectedProfiles, candidates, onProgress);
            else if (!judgments.isEmpty()) onProgress.accept(Map.of("step", "identity_assessment_skipped",
                    "reason", "NOT_REQUIRED"));
            identityClarificationAnswer = clarificationForIdentity(identityAssessment);
            evidenceStatus = judgments.isEmpty() ? EvidenceSufficiency.INSUFFICIENT
                    : judgments.get(0).sufficiency();
            if (assessEvidence && collector != null && candidates.isEmpty())
                onProgress.accept(Map.of("step", "evidence_not_executed", "reason", "NO_CANDIDATES"));
            else if (assessEvidence) onProgress.accept(Map.of("step", "evidence_assessed", "message",
                    "Assessed whether retrieved passages support the question",
                    "candidateCount", candidates.size(), "acceptedCount", judgments.stream()
                            .filter(ChatCompletionClient.SourceJudgment::accepted).count(),
                    "sufficiency", evidenceStatus.name(), "expansionCount", expansionCount));
            int currentSearchSize = topK;
            List<EvidenceObligations.Need> uncoveredNeeds = uncoveredNeeds(evidenceNeeds, judgments);
            List<ChunkSearchHit> initialCandidates = candidates;
            boolean existingCandidatesCoverMissing = uncoveredNeeds.stream()
                    .allMatch(need -> !need.open() && initialCandidates.stream().anyMatch(hit ->
                            potentiallySupports(need, hit, evidenceNeeds, initialCandidates)));
            if (assessEvidence && !uncoveredNeeds.isEmpty() && existingCandidatesCoverMissing) {
                List<ChunkSearchHit> focusedCandidates = initialCandidates.stream()
                        .filter(hit -> uncoveredNeeds.stream().anyMatch(need -> potentiallySupports(need, hit,
                                evidenceNeeds, initialCandidates))).toList();
                EvidenceObligations focusedNeeds = withNeeds(evidenceNeeds, uncoveredNeeds);
                onProgress.accept(Map.of("step", "evidence_recovery", "reason", "EXISTING_CANDIDATES",
                        "missingNeedIds", uncoveredNeeds.stream().map(EvidenceObligations.Need::id).toList(),
                        "candidateCount", focusedCandidates.size()));
                try {
                    evidenceAssessmentCalls++;
                    List<ChatCompletionClient.SourceJudgment> recovery = completion.assessSources(model,
                            evidenceAssessmentQuestion, focusedCandidates, selectedSummaries,
                            crossDocumentIdentityRequired, focusedNeeds);
                    judgments = mergeEvidenceJudgments(candidates, judgments, focusedCandidates, recovery,
                            evidenceNeeds, true);
                    evidenceRecoveryUsed = true;
                    evidenceStatus = evidenceStatus(evidenceNeeds, judgments);
                } catch (RuntimeException failure) {
                    logger.warn("Focused evidence recovery failed: requestId={}, failureType={}",
                            MDC.get("requestId"), failure.getClass().getSimpleName());
                    evidenceRecoveryUsed = true;
                }
                onProgress.accept(Map.of("step", "evidence_recovery_completed", "reason", "EXISTING_CANDIDATES",
                        "status", evidenceStatus.name(), "acceptedCount", judgments.stream()
                                .filter(ChatCompletionClient.SourceJudgment::accepted).count(),
                        "evidenceAssessmentCalls", evidenceAssessmentCalls));
            }
            while (assessEvidence && !evidenceRecoveryUsed && (evidenceStatus != EvidenceSufficiency.SUFFICIENT
                    || identityAssessment.status() == ChatCompletionClient.IdentityStatus.INSUFFICIENT)
                    && retrievalExpansionEnabled
                    && expansionCount < retrievalExpansionMax && expansionCount == 0 && currentSearchSize < 10) {
                int expandedSize = Math.min(10, currentSearchSize + topK);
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
                    List<CandidateLookup> evidenceExpansionLookups = new ArrayList<>();
                    evidenceExpansionLookups.add(new CandidateLookup("summary_evidence_expansion",
                            () -> searchProfiles(retrievalQuery, expandedProfileSize, null, Map.of(), scopeIds),
                            expandedProfileSize));
                    if (!request.question().equals(retrievalQuery)) evidenceExpansionLookups.add(
                            new CandidateLookup("summary_original_evidence_expansion", () -> searchProfiles(
                                    request.question().substring(0,
                                            Math.min(500, request.question().length())), expandedProfileSize,
                                    null, Map.of(), scopeIds), expandedProfileSize));
                    if (!metadataFilters.isEmpty()) evidenceExpansionLookups.add(new CandidateLookup(
                            "metadata_route_evidence_expansion", () -> searchMetadata(
                                    expandedProfileSize, null, metadataFilters, scopeIds), expandedProfileSize));
                    if (!metadataLookupTerms.isEmpty()) evidenceExpansionLookups.add(new CandidateLookup(
                            "metadata_terms_evidence_expansion", () -> searchMetadataTerms(expandedProfileSize, null,
                                            metadataLookupTerms, scopeIds), expandedProfileSize));
                    Map<String, List<DocumentProfileHit>> evidenceExpansionResults = searchCandidatePaths(
                            evidenceExpansionLookups, candidateSearchFailures, onProgress);
                    List<DocumentProfileHit> expandedSummaryProfiles = evidenceExpansionResults.getOrDefault(
                            "summary_evidence_expansion", List.of());
                    if (evidenceExpansionResults.containsKey("summary_original_evidence_expansion"))
                        expandedSummaryProfiles = mergeProfiles(expandedSummaryProfiles,
                                evidenceExpansionResults.get("summary_original_evidence_expansion"),
                                expandedProfileSize);
                    List<DocumentProfileHit> expandedMetadataProfiles = evidenceExpansionResults.getOrDefault(
                            "metadata_route_evidence_expansion", List.of());
                    List<DocumentProfileHit> expandedMetadataTermProfiles = evidenceExpansionResults.getOrDefault(
                            "metadata_terms_evidence_expansion", List.of());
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
                        List<ChatCompletionClient.DocumentJudgment> expandedDocumentJudgments;
                        try {
                            expandedDocumentJudgments = completion.assessDocuments(
                                    routingModel, retrievalQuery, expandedProfiles);
                        } catch (RuntimeException failure) {
                            candidateSearchFailures.add("document_selection_expansion");
                            onProgress.accept(Map.of("step", "document_selection_expansion_failed",
                                    "reason", failure.getClass().getSimpleName()));
                            expandedDocumentJudgments = List.of();
                        }
                        Map<String, DocumentProfileHit> profileUnion = new LinkedHashMap<>();
                        selectedProfiles.forEach(profile -> profileUnion.put(profile.documentId(), profile));
                        expandedDocumentJudgments.stream()
                                .filter(ChatCompletionClient.DocumentJudgment::accepted)
                                .map(ChatCompletionClient.DocumentJudgment::profile)
                                .forEach(profile -> profileUnion.putIfAbsent(profile.documentId(), profile));
                        selectedProfiles = profileUnion.values().stream().limit(selectionLimit()).toList();
                        selectedDocumentIds = selectedProfiles.stream()
                                .map(DocumentProfileHit::documentId).toList();
                        evidenceDescriptions = crossDocumentIdentityRequired
                                ? selectedProfiles : List.copyOf(evidenceProfileCatalog.values());
                        selectedSummaries = evidenceDescriptions.stream().collect(
                                java.util.stream.Collectors.toMap(DocumentProfileHit::documentId,
                                        profile -> limit(profile.summary(), 400) + "; "
                                                + profile.metadataDescription(), (left, right) -> left));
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
                        evidenceQuery, selectedProfiles, expandedSize, Map.of(), chunkSearchSession);
                if (globalRetrieval != null) expanded = chunkSearchSession.fuse(expanded,
                        globalLexical, globalVector, expandedSize * 2);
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
                    List<EvidenceObligations.Need> missing = uncoveredNeeds(evidenceNeeds, judgments);
                    if (!missing.isEmpty()) {
                        List<ChunkSearchHit> focused = expandedCandidates.stream()
                                .filter(hit -> missing.stream().anyMatch(need -> potentiallySupports(need, hit,
                                        evidenceNeeds, expandedCandidates))).toList();
                        EvidenceObligations focusedNeeds = withNeeds(evidenceNeeds, missing);
                        onProgress.accept(Map.of("step", "evidence_recovery", "reason", "EXPANDED_CANDIDATES",
                                "missingNeedIds", missing.stream().map(EvidenceObligations.Need::id).toList(),
                                "candidateCount", focused.size()));
                        List<ChatCompletionClient.SourceJudgment> recovery;
                        try {
                            if (!focused.isEmpty()) evidenceAssessmentCalls++;
                            recovery = focused.isEmpty() ? List.of()
                                    : completion.assessSources(model, evidenceAssessmentQuestion, focused,
                                            selectedSummaries, crossDocumentIdentityRequired, focusedNeeds);
                        } catch (RuntimeException failure) {
                            logger.warn("Expanded evidence recovery failed: requestId={}, failureType={}",
                                    MDC.get("requestId"), failure.getClass().getSimpleName());
                            recovery = List.of();
                        }
                        judgments = mergeEvidenceJudgments(expandedCandidates, judgments, focused, recovery,
                                evidenceNeeds, true);
                    } else {
                        judgments = mergeEvidenceJudgments(expandedCandidates, judgments, List.of(), List.of(),
                                evidenceNeeds, false);
                    }
                    evidenceRecoveryUsed = true;
                    identityAssessment = identityAssessment(judgments);
                    if (!judgments.isEmpty() && crossDocumentIdentityRequired)
                        emitIdentityAssessment(identityAssessment, selectedProfiles, expandedCandidates, onProgress);
                    else if (!judgments.isEmpty()) onProgress.accept(Map.of("step", "identity_assessment_skipped",
                            "reason", "NOT_REQUIRED"));
                    identityClarificationAnswer = clarificationForIdentity(identityAssessment);
                    evidenceStatus = evidenceStatus(evidenceNeeds, judgments);
                    candidates = expandedCandidates;
                    if (collector != null) collector.candidates = candidates;
                    onProgress.accept(Map.of("step", "evidence_reassessed", "message",
                            "Reassessed evidence after bounded retrieval expansion",
                            "candidateCount", candidates.size(), "acceptedCount", judgments.stream()
                                    .filter(ChatCompletionClient.SourceJudgment::accepted).count(),
                            "sufficiency", evidenceStatus.name(), "expansionCount", expansionCount,
                            "evidenceAssessmentCalls", evidenceAssessmentCalls));
                }
                currentSearchSize = expandedSize;
                evidenceRecoveryUsed = true;
            }
            assessedCandidates = candidates;
            sources = evidenceStatus == EvidenceSufficiency.INSUFFICIENT ? List.of()
                    : selectAcceptedSources(judgments, topK);
            List<ChatCompletionClient.SourceJudgment> finalJudgments = judgments;
            if (assessEvidence) onProgress.accept(Map.ofEntries(Map.entry("step", "evidence_validation"),
                    Map.entry("modelSelectedReferences", judgments.stream().filter(
                            ChatCompletionClient.SourceJudgment::modelSelected)
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("supportedNeedIds", judgments.stream().filter(
                            ChatCompletionClient.SourceJudgment::accepted)
                            .flatMap(judgment -> judgment.supportedNeedIds().stream()).distinct().toList()),
                    Map.entry("modelSuggestedSufficiency", judgments.isEmpty() ? "NOT_EXECUTED"
                            : judgments.get(0).modelSufficiency().name()),
                    Map.entry("coverageStatus", evidenceStatus.name()),
                    Map.entry("uncoveredNeedIds", evidenceNeeds.needs().stream()
                            .map(EvidenceObligations.Need::id)
                            .filter(id -> finalJudgments.stream().noneMatch(judgment -> judgment.accepted()
                                    && judgment.supportedNeedIds().contains(id))).toList()),
                    Map.entry("validatedReferences", judgments.stream().filter(
                            ChatCompletionClient.SourceJudgment::accepted)
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("candidateNeedCoverage", judgments.stream().map(judgment -> Map.of(
                            "reference", chunkKey(judgment.hit()),
                            "modelSelected", judgment.modelSelected(),
                            "accepted", judgment.accepted(),
                            "supportedNeedIds", judgment.supportedNeedIds(),
                            "uncertainNeedIds", judgment.uncertainNeedIds(),
                            "reason", judgment.reason())).toList()),
                    Map.entry("uncertainReferences", judgments.stream().filter(judgment ->
                            !judgment.uncertainNeedIds().isEmpty() && !judgment.accepted())
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("rejectedConflictReferences", judgments.stream().filter(judgment ->
                            judgment.modelSelected() && !judgment.accepted())
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("finalStatus", evidenceStatus.name()),
                    Map.entry("evidenceAssessmentCalls", evidenceAssessmentCalls),
                    Map.entry("finalEvidenceReferences", sources.stream().map(this::chunkKey).toList()),
                    Map.entry("recoveryAcceptedReferences", judgments.stream().filter(judgment ->
                            judgment.recovered() && judgment.accepted())
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("recoveryCandidateReferences", judgments.stream()
                            .filter(ChatCompletionClient.SourceJudgment::recovered)
                            .map(judgment -> chunkKey(judgment.hit())).toList()),
                    Map.entry("recoveredNeedIds", judgments.stream().filter(
                            ChatCompletionClient.SourceJudgment::accepted)
                            .flatMap(judgment -> judgment.supportedNeedIds().stream()).distinct().toList()),
                    Map.entry("recoveryTriggered", judgments.stream().anyMatch(
                            ChatCompletionClient.SourceJudgment::recovered))));
            if (assessEvidence) onProgress.accept(Map.of("step", "evidence_selected", "message", "Selected document evidence",
                    "sourceCount", sources.size(), "decisions", judgments.stream()
                            .map(judgment -> Map.of("documentId", judgment.hit().documentId(),
                                    "fileName", judgment.hit().fileName(), "chunkIndex",
                                    judgment.hit().chunkIndex(), "accepted", judgment.accepted(),
                                    "reason", judgment.reason())).toList()));
            if (collector != null) collector.sources = sources;
            if (collector != null) collector.evidenceMode = evidenceMode;
            }
        }
        onProgress.accept(vectorFallbackTrace);
        if (evidenceMode == EvidenceProcessingMode.REVIEWED && assessEvidence
                && shouldSearchChunks && selectedDocumentIds.isEmpty()) {
            if (collector != null) onProgress.accept(Map.of("step", "evidence_not_executed",
                    "reason", "NO_SELECTED_DOCUMENTS"));
            else onProgress.accept(Map.of("step", "evidence_assessed", "message",
                    "No document passages are available to support the answer",
                    "candidateCount", 0, "acceptedCount", 0,
                    "sufficiency", EvidenceSufficiency.INSUFFICIENT.name(), "expansionCount", expansionCount));
        }
        if (collector != null) {
            collector.evidenceStatus = evidenceStatus;
            collector.expansionCount = expansionCount;
            collector.selectedProfiles = selectedProfiles;
            collector.technicalFailure |= !candidateSearchFailures.isEmpty();
            if (!assessEvidence) onProgress.accept(Map.of("step", "evidence_not_executed",
                    "message", "Evidence assessment was disabled for this retrieval test"));
            return new PreparedAnswer(model, request.question(), "", sources, true, null,
                    collector.technicalFailure, evidenceMode == EvidenceProcessingMode.DIRECT,
                    Set.copyOf(vectorFallbackReferences));
        }
        boolean directMode = evidenceMode == EvidenceProcessingMode.DIRECT;
        boolean hasAcceptedEvidence = !sources.isEmpty()
                && (directMode || evidenceStatus != EvidenceSufficiency.INSUFFICIENT);
        ChatRoute route = decision.route();
        String routingReason = decision.reason();
        if (identityClarificationAnswer != null) {
            route = ChatRoute.UNCERTAIN;
            routingReason = "Original passage identity assessment requires clarification: "
                    + identityAssessment.status().name();
        } else if (hasAcceptedEvidence && !explicitNoDocumentSearch) {
            route = explicitDocumentOnly ? ChatRoute.DOCUMENT
                    : selectedTurns.isEmpty() ? ChatRoute.DOCUMENT : ChatRoute.BOTH;
            routingReason = directMode
                    ? "Authorized original document candidates selected for direct answer verification; "
                            + routingReason
                    : "Relevant original document chunks passed evidence review; " + routingReason;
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
            route = !explicitDocumentOnly && route.usesHistory() && !selectedTurns.isEmpty()
                    ? ChatRoute.BOTH : ChatRoute.DOCUMENT;
            routingReason = "Document evidence required by explicit " + request.mode() + " mode; " + routingReason;
        } else if (identityClarificationAnswer == null && explicitDocumentScope && !route.usesDocuments()) {
            route = route.usesHistory() && !selectedTurns.isEmpty() ? ChatRoute.BOTH : ChatRoute.DOCUMENT;
            routingReason = "Document evidence restricted to the explicitly selected document; " + routingReason;
        }
        if (identityClarificationAnswer == null && explicitDocumentOnly) {
            route = ChatRoute.DOCUMENT;
        }
        boolean finalEvidencePolicyRequired = !historyOnlyRoute && (!candidateSearchFailures.isEmpty()
                || decision.knowledgeBaseSearchIntent() == KnowledgeBaseSearchIntent.REQUIRED);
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
        boolean documentEvidenceRequired = !historyOnlyRoute && !explicitNoDocumentSearch
                && request.mode() != ChatMode.HYBRID
                && identityClarificationAnswer == null && (route.usesDocuments() || decision.documentEvidenceRequired()
                        || decision.knowledgeBaseSearchIntent() == KnowledgeBaseSearchIntent.REQUIRED
                        || !exactMetadataCandidateIds.isEmpty() || finalEvidencePolicyRequired);
        onProgress.accept(Map.of("step", "route_selected", "message", "Selected final answer sources",
                "route", route.name(), "mode", request.mode() == null ? "AUTO" : request.mode().name(),
                "routingModelPurpose", routingModel.usageType().name(), "documentEvidenceRequired",
                documentEvidenceRequired, "evidenceStatus",
                directMode ? "NOT_REVIEWED" : evidenceStatus.name(), "reason", routingReason,
                "searchQuery", route.usesDocuments() ? retrievalQuestion : "",
                "evidenceMode", evidenceMode.name()));
        List<ChunkSearchHit> selectedSources = sources;
        EvidenceInputPolicy.Plan finalEvidencePlan = EvidenceInputPolicy.prepare(
                evidenceAssessmentQuestion, assessedCandidates);
        Map<String, String> evidenceTextByKey = new LinkedHashMap<>();
        for (int index = 0; index < assessedCandidates.size(); index++)
            evidenceTextByKey.put(chunkKey(assessedCandidates.get(index)),
                    finalEvidencePlan.fragments().get(index).text());
        Map<String, ChatCompletionClient.SourceJudgment> judgmentByKey = judgments.stream()
                .collect(java.util.stream.Collectors.toMap(value -> chunkKey(value.hit()), value -> value,
                        (left, right) -> left));
        String documentContext = IntStream.range(0, selectedSources.size())
                .mapToObj(index -> {
                    ChunkSearchHit source = selectedSources.get(index);
                    ChatCompletionClient.SourceJudgment judgment = judgmentByKey.get(chunkKey(source));
                    boolean confirmed = judgment != null && judgment.accepted();
                    boolean fallbackCandidate = vectorFallbackReferences.contains(chunkKey(source));
                    String label = directMode ? fallbackCandidate
                            ? "VECTOR_FALLBACK - VERIFY AGAINST THE QUESTION"
                            : "UNREVIEWED RETRIEVED CANDIDATE"
                            : confirmed ? "CONFIRMED" : "UNCERTAIN - VERIFY AGAINST THE QUESTION";
                    String needs = judgment == null ? "" : confirmed
                            ? judgment.supportedNeedIds().toString() : judgment.uncertainNeedIds().toString();
                    String referenceLabel = directMode ? "[" + (index + 1) + "] [" + label + "] "
                            : "[" + (index + 1) + "] [" + label + "; needIds=" + needs + "] ";
                    return referenceLabel + source.fileName() + ": "
                            + evidenceTextByKey.getOrDefault(chunkKey(source), "");
                })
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
        if (route.usesDocuments() && !contextualTurns.isEmpty()) {
            if (!context.isEmpty()) context.append('\n');
            context.append("Prior conversation for reference resolution and comparison only. Earlier assistant "
                    + "answers may be correct, stale, or wrong; check each claim against the original document "
                    + "passages below before using it. Do not cite a prior answer as document evidence:\n");
            for (int index = 0; index < contextualTurns.size(); index++) {
                var turn = contextualTurns.get(index);
                context.append(index + 1).append(". User: ").append(limit(turn.question(), 300))
                        .append("\n   Previous assistant answer (unverified): ")
                        .append(limit(turn.answer(), 600)).append('\n');
            }
        }
        if (!documentContext.isEmpty()) {
            if (!context.isEmpty()) context.append('\n');
            context.append("Document evidence status: ")
                    .append(directMode ? "NOT_INDEPENDENTLY_REVIEWED" : evidenceStatus.name())
                    .append(". Distinguish supported facts from missing facts.\n");
            if (directMode) context.append("These are authorized original retrieved passages and have not been "
                    + "independently semantically reviewed. Verify each claim against the user's complete original "
                    + "question and the passage text. Do not assume every candidate is relevant.\n");
            if (selectedSources.stream().anyMatch(source -> vectorFallbackReferences.contains(chunkKey(source))))
                context.append("Some passages are marked VECTOR_FALLBACK. They were retained only after normal "
                        + "retrieval produced no candidates and their raw vector scores were below the normal "
                        + "threshold. Retrieval rank and vector score do not establish relevance. Verify the "
                        + "requested subject, fact, and applicable conditions against the original passage. Do not "
                        + "reuse facts from similar subjects or fill missing values from other candidates. If the "
                        + "passages do not directly support the answer, state that the evidence is insufficient.\n");
            if (sources.stream().anyMatch(source -> {
                ChatCompletionClient.SourceJudgment judgment = judgmentByKey.get(chunkKey(source));
                return judgment != null && !judgment.accepted();
            })) context.append("Passages labeled UNCERTAIN are original retrieved text, not verified facts. "
                    + "Use them only to check whether the passage directly supports the requested target and fact. "
                    + "Do not state or cite a claim from an uncertain passage unless its original text supports it; "
                    + "otherwise say that the information remains unconfirmed.\n");
            if (evidenceStatus == EvidenceSufficiency.PARTIAL)
                context.append("Evidence coverage is partial. State confirmed facts with citations and identify "
                        + "what remains unconfirmed. Passages marked UNCERTAIN are not established facts. Do not "
                        + "turn a historical fact into a present one.\n");
            context.append("Document passages:\n").append(documentContext);
            if (selectedSources.stream().map(ChunkSearchHit::documentId).distinct().count() > 1)
                context.append("\nThese passages come from different documents. Compare all passages about "
                        + "the requested fact before answering. A dated past range is historical evidence, "
                        + "not proof of a present state. If no passage directly establishes the present state, "
                        + "describe what each document records and say that the present state is unconfirmed.\n");
            if (identityAssessment.status() == ChatCompletionClient.IdentityStatus.SAME_ENTITY) {
                context.append("\nCross-document identity check: original passages support the same entity. "
                        + "Summarize only supported facts. If nonessential values conflict across documents, "
                        + "attribute each value to its source or omit it; do not force a single value.\n");
            }
        }
        ResolvedModel answerModel = route.usesDocuments()
                ? models.resolve(ModelPurpose.ANSWER).orElse(routingModel) : model;
        onProgress.accept(Map.of("step", "final_answer_model_selected", "message",
                "Selected model for final answer", "purpose", answerModel.usageType().name(),
                "provider", answerModel.provider().name(), "modelId", answerModel.modelId(),
                "evidenceMode", evidenceMode.name()));
        onProgress.accept(Map.of("step", "model_call_plan", "mode", evidenceMode.name(),
                "evidenceModelCalls", directMode ? 0 : evidenceAssessmentCalls,
                "finalAnswerModelCalls", identityClarificationAnswer != null
                        || documentEvidenceRequired && sources.isEmpty() ? 0 : 1));
        return new PreparedAnswer(answerModel, request.question(), context.toString(), sources,
                documentEvidenceRequired, identityClarificationAnswer,
                !candidateSearchFailures.isEmpty(), directMode && route.usesDocuments() && !sources.isEmpty(),
                Set.copyOf(vectorFallbackReferences));
    }

    private void saveConversationTurn(ChatRequest request, Long userId, String answer,
            List<ChunkSearchHit> sources,
            Consumer<Map<String, Object>> onProgress) {
        if (userId == null) return;
        onProgress.accept(Map.of("step", "saving_conversation",
                "message", "Saving the completed turn to conversation history"));
        history.append(userId, request.conversationId(), request.question(), answer, sources);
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

    private List<EvidenceObligations.Need> uncoveredNeeds(EvidenceObligations obligations,
            List<ChatCompletionClient.SourceJudgment> judgments) {
        Set<String> covered = judgments.stream().filter(ChatCompletionClient.SourceJudgment::accepted)
                .flatMap(value -> value.supportedNeedIds().stream())
                .collect(java.util.stream.Collectors.toSet());
        boolean openStillPartial = obligations.needs().stream().anyMatch(EvidenceObligations.Need::open)
                && judgments.stream().anyMatch(value -> value.sufficiency() == EvidenceSufficiency.PARTIAL);
        return obligations.needs().stream()
                .filter(need -> !covered.contains(need.id()) || need.open() && openStillPartial).toList();
    }

    private List<ChatCompletionClient.SourceJudgment> normalizeJudgments(
            List<ChatCompletionClient.SourceJudgment> judgments, EvidenceObligations obligations) {
        if (obligations.needs().size() != 1) return judgments;
        String needId = obligations.needs().get(0).id();
        return judgments.stream().map(value -> value.accepted() && value.supportedNeedIds().isEmpty()
                ? new ChatCompletionClient.SourceJudgment(value.hit(), true, value.reason(), value.sufficiency(),
                        value.identityAssessment(), value.modelSelected(), value.recovered(), List.of(needId),
                        value.structured(), value.modelSufficiency(), value.uncertainNeedIds())
                : value).toList();
    }

    private boolean potentiallySupports(EvidenceObligations.Need need, ChunkSearchHit hit,
            EvidenceObligations obligations, List<ChunkSearchHit> candidates) {
        if (need.open()) return true;
        if (EvidenceObligations.containsName(hit.content(), need.target())) return true;
        if (obligations.documentSubjects().getOrDefault(hit.documentId(), List.of()).stream()
                .anyMatch(subject -> subject.equalsIgnoreCase(need.target()))) return true;
        return candidates.stream().anyMatch(anchor -> !anchor.equals(hit)
                && EvidenceObligations.containsName(anchor.content(), need.target())
                && hit.documentId().equals(anchor.documentId())
                && hit.ingestionId().equals(anchor.ingestionId())
                && Math.abs(hit.chunkIndex() - anchor.chunkIndex()) == 1
                && Math.abs(hit.startOffset() - anchor.endOffset()) <= 200);
    }

    private EvidenceObligations withNeeds(EvidenceObligations source,
            List<EvidenceObligations.Need> needs) {
        return new EvidenceObligations(needs, source.documentSubjects(), source.originalQuestion(),
                source.resolvedQuestion());
    }

    private String completeAnswer(PreparedAnswer prepared, ChatRequest request) {
        return prepared.directEvidence()
                ? completion.completeDirect(prepared.model(), prepared.question(), prepared.context(),
                        request.temperature(), request.maxTokens())
                : completion.complete(prepared.model(), prepared.question(), prepared.context(),
                        request.temperature(), request.maxTokens());
    }

    private void streamAnswer(PreparedAnswer prepared, ChatRequest request, Consumer<String> onToken) {
        if (prepared.directEvidence())
            completion.streamDirect(prepared.model(), prepared.question(), prepared.context(),
                    request.temperature(), request.maxTokens(), onToken);
        else completion.stream(prepared.model(), prepared.question(), prepared.context(),
                request.temperature(), request.maxTokens(), onToken);
    }

    private void emitCitationMapping(String answer, List<ChunkSearchHit> sources,
            Consumer<Map<String, Object>> onProgress, EvidenceProcessingMode mode,
            Set<String> vectorFallbackReferences) {
        Matcher matcher = Pattern.compile("\\[(\\d+)\\]").matcher(answer == null ? "" : answer);
        Set<Integer> cited = new LinkedHashSet<>();
        Set<String> invalid = new LinkedHashSet<>();
        while (matcher.find()) {
            try {
                long parsed = Long.parseLong(matcher.group(1));
                if (parsed < 1 || parsed > sources.size()) invalid.add(matcher.group(1));
                else cited.add((int) parsed);
            } catch (NumberFormatException failure) {
                invalid.add(matcher.group(1));
            }
        }
        List<Map<String, Object>> mapping = cited.stream().sorted().map(citation -> {
            ChunkSearchHit source = sources.get(citation - 1);
            return Map.<String, Object>of("citation", citation, "reference", chunkKey(source),
                    "documentId", source.documentId(), "ingestionId", source.ingestionId(),
                    "chunkIndex", source.chunkIndex(), "retrievalStatus",
                    vectorFallbackReferences.contains(chunkKey(source)) ? "VECTOR_FALLBACK" : "NORMAL");
        }).toList();
        onProgress.accept(Map.of("step", "answer_citation_mapping", "mode", mode.name(),
                "providedSourceCount", sources.size(), "citedSourceCount", mapping.size(),
                "providedReferences", sources.stream().map(this::chunkKey).toList(),
                "citedSources", mapping, "invalidCitationNumbers", invalid));
    }

    private DirectSourceSelection selectDirectSources(List<ChunkSearchHit> candidates,
            EvidenceInputPolicy.Plan plan, String question, Iterable<DocumentProfileHit> profiles) {
        Map<String, List<String>> subjectsByDocument = new LinkedHashMap<>();
        Set<String> knownSubjects = new LinkedHashSet<>();
        Pattern subjectPattern = Pattern.compile("(?:^|; )Subject: ([^;]+)");
        for (DocumentProfileHit profile : profiles) {
            Matcher matcher = subjectPattern.matcher(profile.metadataDescription());
            while (matcher.find()) {
                String subject = matcher.group(1).trim();
                if (!subject.isEmpty()) {
                    subjectsByDocument.computeIfAbsent(profile.documentId(), ignored -> new ArrayList<>())
                            .add(subject);
                    knownSubjects.add(subject);
                }
            }
        }
        List<String> requestedSubjects = knownSubjects.stream()
                .filter(subject -> EvidenceObligations.containsName(question, subject)).toList();
        Map<String, ChunkSearchHit> unique = new LinkedHashMap<>();
        List<Map<String, Object>> excluded = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            ChunkSearchHit hit = candidates.get(index);
            EvidenceInputPolicy.Fragment fragment = plan.fragments().get(index);
            String reason = fragment.text().isBlank() ? "NO_TEXT_WITHIN_CONTEXT_BUDGET"
                    : fragment.association() == EvidenceInputPolicy.Association.CONFLICT
                            ? "CONFIRMED_REQUESTED_IDENTIFIER_CONFLICT"
                            : directSubjectConflict(hit, requestedSubjects, knownSubjects,
                                    subjectsByDocument) ? "CONFIRMED_REQUESTED_SUBJECT_CONFLICT" : null;
            if (reason != null) {
                excluded.add(Map.of("reference", chunkKey(hit), "rank", index + 1, "reason", reason));
                continue;
            }
            String key = chunkKey(hit);
            if (unique.putIfAbsent(key, hit) != null)
                excluded.add(Map.of("reference", key, "rank", index + 1, "reason", "DUPLICATE_SOURCE"));
        }
        return new DirectSourceSelection(List.copyOf(unique.values()), List.copyOf(excluded));
    }

    private boolean directSubjectConflict(ChunkSearchHit hit, List<String> requestedSubjects,
            Set<String> knownSubjects, Map<String, List<String>> subjectsByDocument) {
        if (requestedSubjects.isEmpty() || subjectsByDocument.getOrDefault(hit.documentId(), List.of()).isEmpty())
            return false;
        boolean requestedInPassage = requestedSubjects.stream()
                .anyMatch(subject -> EvidenceObligations.containsName(hit.content(), subject));
        if (requestedInPassage) return false;
        return knownSubjects.stream().filter(subject -> !requestedSubjects.contains(subject))
                .anyMatch(subject -> EvidenceObligations.containsName(hit.content(), subject));
    }

    private List<Map<String, Object>> candidateSnapshot(List<ChunkSearchHit> candidates,
            Set<String> vectorFallbackReferences) {
        return java.util.stream.IntStream.range(0, candidates.size()).mapToObj(index -> {
            ChunkSearchHit hit = candidates.get(index);
            return Map.<String, Object>of("rank", index + 1, "reference", chunkKey(hit),
                    "documentId", hit.documentId(), "ingestionId", hit.ingestionId(),
                    "chunkIndex", hit.chunkIndex(), "score", hit.score(), "retrievalStatus",
                    vectorFallbackReferences.contains(chunkKey(hit)) ? "VECTOR_FALLBACK" : "NORMAL");
        }).toList();
    }

    private List<Map<String, Object>> directSourceTrace(List<ChunkSearchHit> sources,
            List<ChunkSearchHit> candidates, EvidenceInputPolicy.Plan plan,
            Set<String> vectorFallbackReferences) {
        Map<String, Integer> candidateIndexes = new LinkedHashMap<>();
        for (int index = 0; index < candidates.size(); index++)
            candidateIndexes.put(chunkKey(candidates.get(index)), index);
        return java.util.stream.IntStream.range(0, sources.size()).mapToObj(index -> {
            ChunkSearchHit hit = sources.get(index);
            int candidateIndex = candidateIndexes.get(chunkKey(hit));
            EvidenceInputPolicy.Fragment fragment = plan.fragments().get(candidateIndex);
            return Map.<String, Object>ofEntries(Map.entry("citation", index + 1),
                    Map.entry("reference", chunkKey(hit)), Map.entry("documentId", hit.documentId()),
                    Map.entry("ingestionId", hit.ingestionId()), Map.entry("chunkIndex", hit.chunkIndex()),
                    Map.entry("originalLength", fragment.originalLength()),
                    Map.entry("inputLength", fragment.text().length()),
                    Map.entry("truncated", fragment.truncated()), Map.entry("ranges", fragment.ranges()),
                    Map.entry("retrievalRank", candidateIndex + 1), Map.entry("retrievalStatus",
                            vectorFallbackReferences.contains(chunkKey(hit)) ? "VECTOR_FALLBACK" : "NORMAL"));
        }).toList();
    }

    private String candidateFingerprint(List<ChunkSearchHit> candidates) {
        String ordered = candidates.stream().map(this::chunkKey)
                .collect(java.util.stream.Collectors.joining("\n"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(ordered.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private EvidenceSufficiency evidenceStatus(EvidenceObligations obligations,
            List<ChatCompletionClient.SourceJudgment> judgments) {
        Set<String> covered = judgments.stream().filter(ChatCompletionClient.SourceJudgment::accepted)
                .flatMap(value -> value.supportedNeedIds().stream())
                .collect(java.util.stream.Collectors.toSet());
        boolean uncertain = judgments.stream().anyMatch(value -> !value.uncertainNeedIds().isEmpty());
        if (covered.isEmpty()) return uncertain ? EvidenceSufficiency.PARTIAL : EvidenceSufficiency.INSUFFICIENT;
        if (obligations.needs().stream().allMatch(need -> covered.contains(need.id()))) {
            boolean open = obligations.needs().stream().anyMatch(EvidenceObligations.Need::open);
            return open && !judgments.isEmpty() ? judgments.get(0).modelSufficiency()
                    : EvidenceSufficiency.SUFFICIENT;
        }
        return EvidenceSufficiency.PARTIAL;
    }

    private List<ChatCompletionClient.SourceJudgment> mergeEvidenceJudgments(
            List<ChunkSearchHit> allCandidates, List<ChatCompletionClient.SourceJudgment> previous,
            List<ChunkSearchHit> reviewedCandidates, List<ChatCompletionClient.SourceJudgment> reviewed,
            EvidenceObligations obligations, boolean recovered) {
        previous = normalizeJudgments(previous, obligations);
        reviewed = normalizeJudgments(reviewed, obligations);
        Map<String, ChatCompletionClient.SourceJudgment> previousByKey = previous.stream().collect(
                java.util.stream.Collectors.toMap(value -> chunkKey(value.hit()), value -> value,
                        (left, right) -> mergeJudgment(left, right, recovered)));
        Map<String, ChatCompletionClient.SourceJudgment> reviewedByKey = reviewed.stream().collect(
                java.util.stream.Collectors.toMap(value -> chunkKey(value.hit()), value -> value,
                        (left, right) -> mergeJudgment(left, right, recovered)));
        Set<String> reviewedKeys = reviewedCandidates.stream().map(this::chunkKey)
                .collect(java.util.stream.Collectors.toSet());
        List<ChatCompletionClient.SourceJudgment> merged = new ArrayList<>();
        for (ChunkSearchHit hit : allCandidates) {
            String key = chunkKey(hit);
            ChatCompletionClient.SourceJudgment old = previousByKey.get(key);
            ChatCompletionClient.SourceJudgment update = reviewedByKey.get(key);
            Set<String> supported = new LinkedHashSet<>();
            Set<String> uncertain = new LinkedHashSet<>();
            if (old != null) {
                if (old.accepted()) supported.addAll(old.supportedNeedIds());
                uncertain.addAll(old.uncertainNeedIds());
            }
            if (update != null) {
                if (update.accepted()) supported.addAll(update.supportedNeedIds());
                uncertain.addAll(update.uncertainNeedIds());
            }
            uncertain.removeAll(supported);
            boolean accepted = !supported.isEmpty();
            boolean selected = (old != null && old.modelSelected()) || (update != null && update.modelSelected());
            String reason = accepted ? "Validated support retained across evidence review"
                    : !uncertain.isEmpty() ? "Relevant passage retained for final verification"
                    : update != null ? update.reason() : old != null ? old.reason() : "Model did not select passage";
            EvidenceSufficiency suggested = update != null ? update.modelSufficiency()
                    : old != null ? old.modelSufficiency() : EvidenceSufficiency.INSUFFICIENT;
            merged.add(new ChatCompletionClient.SourceJudgment(hit, accepted, reason,
                    EvidenceSufficiency.INSUFFICIENT, old != null ? old.identityAssessment()
                            : update != null ? update.identityAssessment()
                                    : ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(),
                    selected, recovered && reviewedKeys.contains(key)
                            || old != null && old.recovered(), List.copyOf(supported), true, suggested,
                    List.copyOf(uncertain)));
        }
        EvidenceSufficiency status = evidenceStatus(obligations, merged);
        return merged.stream().map(value -> new ChatCompletionClient.SourceJudgment(value.hit(),
                value.accepted(), value.reason(), status, value.identityAssessment(), value.modelSelected(),
                value.recovered(), value.supportedNeedIds(), value.structured(), value.modelSufficiency(),
                value.uncertainNeedIds())).toList();
    }

    private ChatCompletionClient.SourceJudgment mergeJudgment(ChatCompletionClient.SourceJudgment left,
            ChatCompletionClient.SourceJudgment right, boolean recovered) {
        Set<String> supported = new LinkedHashSet<>(left.supportedNeedIds());
        supported.addAll(right.supportedNeedIds());
        Set<String> uncertain = new LinkedHashSet<>(left.uncertainNeedIds());
        uncertain.addAll(right.uncertainNeedIds());
        uncertain.removeAll(supported);
        return new ChatCompletionClient.SourceJudgment(left.hit(), left.accepted() || right.accepted(),
                left.accepted() || right.accepted() ? "Validated support retained across evidence review"
                        : "Relevant passage retained for final verification",
                right.sufficiency(), right.identityAssessment(), left.modelSelected() || right.modelSelected(),
                recovered || left.recovered() || right.recovered(), List.copyOf(supported), true,
                right.modelSufficiency(), List.copyOf(uncertain));
    }

    /** Preserve confirmed evidence first, then add a bounded number of uncertain passages for verification. */
    private List<ChunkSearchHit> selectAcceptedSources(
            List<ChatCompletionClient.SourceJudgment> judgments, int limit) {
        Map<String, List<ChunkSearchHit>> byDocument = new LinkedHashMap<>();
        judgments.stream().filter(value -> value.accepted() || !value.uncertainNeedIds().isEmpty())
                .sorted(java.util.Comparator.comparing(value -> !value.accepted()))
                .map(ChatCompletionClient.SourceJudgment::hit)
                .forEach(hit -> byDocument.computeIfAbsent(hit.documentId(), ignored -> new ArrayList<>())
                        .add(hit));
        List<ChunkSearchHit> selected = new ArrayList<>();
        for (int depth = 0; selected.size() < limit; depth++) {
            boolean added = false;
            for (List<ChunkSearchHit> hits : byDocument.values()) {
                if (depth < hits.size() && selected.size() < limit) {
                    selected.add(hits.get(depth));
                    added = true;
                }
            }
            if (!added) break;
        }
        return List.copyOf(selected);
    }

    /** 在已选文档范围内执行混合检索；扩展时只增加每份文档的候选数量。 */
    private List<ChunkSearchHit> globalResults(
            java.util.concurrent.CompletableFuture<List<ChunkSearchHit>> future, String channel,
            ChunkSearchService.GlobalRetrieval retrieval, boolean vector,
            List<String> failures, Consumer<Map<String, Object>> onProgress) {
        try {
            List<ChunkSearchHit> hits = future.join();
            Map<String, Object> event = channelTrace(channel, retrieval.metric(vector));
            event.put("hits", java.util.stream.IntStream.range(0, Math.min(hits.size(), 50))
                    .mapToObj(index -> Map.of("documentId", hits.get(index).documentId(),
                            "ingestionId", hits.get(index).ingestionId(),
                            "chunkIndex", hits.get(index).chunkIndex(), "rank", index + 1,
                            "rawScore", hits.get(index).score())).toList());
            event.put("hitDetailsTruncated", hits.size() > 50);
            onProgress.accept(event);
            return hits;
        } catch (java.util.concurrent.CompletionException failure) {
            failures.add(channel);
            onProgress.accept(channelTrace(channel, retrieval.metric(vector)));
            return List.of();
        }
    }

    private Map<String, Object> channelTrace(String channel, ChunkSearchService.ChannelMetric metric) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("step", channel);
        if (metric == null) {
            event.put("status", "NOT_EXECUTED");
            event.put("esRequestCount", 0);
            event.put("reason", "NO_CHANNEL_RESULT");
            return event;
        }
        event.put("channel", metric.channel());
        event.put("scope", metric.documentId() == null ? "AUTHORIZED_GLOBAL_SCOPE" : "DOCUMENT_SCOPE");
        event.put("documentId", metric.documentId());
        event.put("documentVersion", metric.documentVersion());
        event.put("authorizedDocumentVersions", metric.authorizedVersions());
        event.put("authorizedScopeCount", metric.authorizedScopeCount());
        event.put("authorizedScopeTruncated", metric.authorizedScopeCount() > metric.authorizedVersions().size());
        event.put("status", metric.status());
        event.put("esCalled", metric.esRequestCount() > 0);
        event.put("esRequestCount", metric.esRequestCount());
        event.put("requestSize", metric.requestSize());
        event.put("count", metric.count());
        event.put("deduplicatedCount", metric.distinctCount());
        event.put("totalHits", metric.totalHits());
        event.put("totalHitsRelation", metric.totalHitsRelation());
        event.put("durationMs", metric.durationMs() < 0 ? null : metric.durationMs());
        event.put("k", metric.k());
        event.put("numCandidates", metric.numCandidates());
        event.put("reason", metric.reason());
        event.put("degraded", "FAILED".equals(metric.status()) || "NOT_EXECUTED".equals(metric.status()));
        event.values().removeIf(java.util.Objects::isNull);
        return event;
    }

    private Map<String, Object> skippedChannelTrace(String channel, String reason) {
        return Map.of("step", channel, "channel", channel, "status", "NOT_EXECUTED",
                "esCalled", false, "esRequestCount", 0, "count", 0, "reason", reason,
                "degraded", false);
    }

    private Map<String, Object> initialVectorFallbackTrace(VectorRetrievalSettings settings, String reason) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("step", "vector_fallback");
        event.put("enabled", settings.fallbackEnabled());
        event.put("eligible", false);
        event.put("triggered", false);
        event.put("reason", reason);
        event.put("normalThreshold", settings.minimumScore());
        event.put("fallbackThreshold", settings.fallbackMinimumScore());
        event.put("fallbackTopK", settings.fallbackTopK());
        event.put("normalCandidateCount", 0);
        event.put("rawVectorCandidateCount", 0);
        event.put("uniqueVectorCandidateCount", 0);
        event.put("eligibleFallbackCandidateCount", 0);
        event.put("recoveredCandidateCount", 0);
        event.put("rejectedCandidateCount", 0);
        event.put("selectedReferences", List.of());
        event.put("candidates", List.of());
        event.put("candidateDetailsTruncated", false);
        return event;
    }

    private VectorFallbackDecision evaluateVectorFallback(EvidenceProcessingMode mode,
            boolean documentRetrievalRequired, Iterable<DocumentProfileHit> profiles, String question, int topK,
            ChunkSearchService.GlobalRetrieval globalRetrieval, List<ChunkSearchHit> globalVector,
            List<ChunkSearchHit> globalLexical, ChunkSearchService.AnswerSearchSession session,
            List<ChunkSearchHit> normalCandidates) {
        VectorRetrievalSettings settings = currentVectorRetrievalSettings();
        boolean globalVectorCompleted = globalRetrieval != null && globalRetrieval.metric(true) != null
                && "COMPLETED".equals(globalRetrieval.metric(true).status());
        ChunkSearchService.VectorFallbackResult result = session.vectorFallbackCandidates(globalVector,
                globalVectorCompleted, Math.min(settings.fallbackTopK(), Math.max(1, topK * 2)));
        List<ChunkSearchService.ChannelMetric> metrics = new ArrayList<>(session.metrics());
        if (globalRetrieval != null) {
            if (globalRetrieval.metric(false) != null) metrics.add(globalRetrieval.metric(false));
            if (globalRetrieval.metric(true) != null) metrics.add(globalRetrieval.metric(true));
        }
        boolean keywordFailed = metrics.stream().anyMatch(metric -> metric.channel().endsWith("keyword")
                && "FAILED".equals(metric.status()));
        boolean keywordCompleted = metrics.stream().anyMatch(metric -> metric.channel().endsWith("keyword")
                && "COMPLETED".equals(metric.status()));
        Set<String> keywordReferences = new LinkedHashSet<>();
        globalLexical.forEach(hit -> keywordReferences.add(chunkKey(hit)));
        session.rankings().forEach(ranking -> ranking.lexical().forEach(item ->
                keywordReferences.add(chunkKey(item.hit()))));
        boolean vectorCompleted = metrics.stream().anyMatch(metric -> metric.channel().endsWith("vector")
                && "COMPLETED".equals(metric.status()));
        boolean vectorFailed = metrics.stream().anyMatch(metric -> metric.channel().endsWith("vector")
                && "FAILED".equals(metric.status()));

        String reason;
        if (!settings.fallbackEnabled()) reason = "DISABLED";
        else if (mode != EvidenceProcessingMode.DIRECT) reason = "MODE_NOT_DIRECT";
        else if (!documentRetrievalRequired) reason = "DOCUMENT_RETRIEVAL_NOT_REQUIRED";
        else if (!normalCandidates.isEmpty()) reason = "NORMAL_CANDIDATES_PRESENT";
        else if (keywordFailed) reason = "KEYWORD_CHANNEL_FAILED";
        else if (!keywordCompleted) reason = "KEYWORD_CHANNEL_NOT_CONFIRMED";
        else if (!keywordReferences.isEmpty()) reason = "KEYWORD_CANDIDATES_PRESENT";
        else if (!session.embeddingConfigured()) reason = "EMBEDDING_NOT_CONFIGURED";
        else if (!"SUCCESS".equals(session.embeddingStatus())) reason = "QUERY_EMBEDDING_FAILED";
        else if (!vectorCompleted && vectorFailed) reason = "VECTOR_CHANNEL_FAILED";
        else if (!vectorCompleted) reason = "VECTOR_CHANNEL_NOT_EXECUTED";
        else if (result.rawCandidateCount() == 0) reason = "NO_VECTOR_RESULTS";
        else if (result.atOrAboveNormalThresholdCount() > 0) reason = "NORMAL_VECTOR_CANDIDATE_PRESENT";
        else if (result.eligibleFallbackCandidateCount() == 0) reason = "BELOW_FALLBACK_THRESHOLD";
        else reason = "SOURCE_VALIDATION_PENDING";

        boolean gatePassed = "SOURCE_VALIDATION_PENDING".equals(reason);
        List<ChunkSearchService.VectorFallbackCandidate> proposed = gatePassed ? result.candidates() : List.of();
        List<ChunkSearchHit> proposedHits = proposed.stream()
                .map(ChunkSearchService.VectorFallbackCandidate::hit).toList();
        List<ChunkSearchHit> recovered = List.of();
        List<Map<String, Object>> sourceExclusions = List.of();
        if (gatePassed && !proposedHits.isEmpty()) {
            EvidenceInputPolicy.Plan plan = EvidenceInputPolicy.prepare(question, proposedHits);
            DirectSourceSelection sourceSelection = selectDirectSources(proposedHits, plan, question, profiles);
            Set<String> allowed = sourceSelection.sources().stream().map(this::chunkKey)
                    .collect(java.util.stream.Collectors.toSet());
            recovered = proposedHits.stream().filter(hit -> allowed.contains(chunkKey(hit))).toList();
            sourceExclusions = sourceSelection.excluded();
            reason = recovered.isEmpty() ? "ALL_CANDIDATES_REJECTED_BY_SOURCE_RULES" : "RECOVERED";
        }

        Set<String> recoveredReferences = recovered.stream().map(this::chunkKey)
                .collect(java.util.stream.Collectors.toSet());
        Map<String, String> sourceRejectionReasons = sourceExclusions.stream().collect(
                java.util.stream.Collectors.toMap(entry -> String.valueOf(entry.get("reference")),
                        entry -> String.valueOf(entry.get("reason")), (left, right) -> left));
        Map<String, Integer> proposedRanks = new LinkedHashMap<>();
        for (int index = 0; index < proposedHits.size(); index++)
            proposedRanks.put(chunkKey(proposedHits.get(index)), index + 1);
        String outcomeReason = reason;
        List<Map<String, Object>> candidateDetails = result.diagnostics().stream().map(candidate -> {
            ChunkSearchHit hit = candidate.hit();
            String reference = chunkKey(hit);
            String filterReason = sourceRejectionReasons.get(reference);
            if (filterReason == null && !candidate.eligible()) filterReason = candidate.reason();
            if (filterReason == null && !gatePassed && candidate.eligible()) filterReason = outcomeReason;
            if (filterReason == null && gatePassed && !recoveredReferences.contains(reference))
                filterReason = proposedRanks.containsKey(reference) ? "SOURCE_LIMIT_OR_DUPLICATE"
                        : "FALLBACK_TOP_K_LIMIT";
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("reference", reference);
            detail.put("fileName", hit.fileName());
            detail.put("documentId", hit.documentId());
            detail.put("ingestionId", hit.ingestionId());
            detail.put("chunkIndex", hit.chunkIndex());
            detail.put("rawVectorScore", candidate.rawScore());
            detail.put("rawVectorRank", candidate.rank());
            detail.put("channelRanks", candidate.channelRanks());
            detail.put("meetsFallbackThreshold", candidate.eligible());
            detail.put("recovered", recoveredReferences.contains(reference));
            detail.put("filterReason", filterReason);
            detail.values().removeIf(java.util.Objects::isNull);
            return detail;
        }).toList();
        Map<String, Object> event = new LinkedHashMap<>(initialVectorFallbackTrace(settings, reason));
        event.put("eligible", gatePassed && !recovered.isEmpty());
        event.put("triggered", !recovered.isEmpty());
        event.put("normalCandidateCount", normalCandidates.size());
        event.put("rawVectorCandidateCount", result.rawCandidateCount());
        event.put("uniqueVectorCandidateCount", result.uniqueVectorCandidateCount());
        event.put("eligibleFallbackCandidateCount", result.eligibleFallbackCandidateCount());
        event.put("recoveredCandidateCount", recovered.size());
        event.put("rejectedCandidateCount", result.uniqueVectorCandidateCount() - recovered.size());
        event.put("sourceRejectedCandidateCount", sourceExclusions.size());
        event.put("selectedReferences", recovered.stream().map(this::chunkKey).toList());
        event.put("candidates", candidateDetails);
        event.put("candidateDetailsTruncated", result.uniqueVectorCandidateCount() > candidateDetails.size());
        return new VectorFallbackDecision(!recovered.isEmpty(), recovered,
                Set.copyOf(recoveredReferences), event);
    }

    private Map<String, Object> retrievalSummaryTrace(ChunkSearchService.AnswerSearchSession session,
            ChunkSearchService.GlobalRetrieval global, List<ChunkSearchHit> fusedCandidates,
            Map<String, Object> vectorFallback) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("step", "retrieval_summary");
        List<ChunkSearchService.ChannelMetric> metrics = new ArrayList<>(session.metrics());
        if (global != null) {
            if (global.metric(false) != null) metrics.add(global.metric(false));
            if (global.metric(true) != null) metrics.add(global.metric(true));
        }
        boolean keywordExecuted = metrics.stream().anyMatch(metric -> metric.channel().endsWith("keyword")
                && "COMPLETED".equals(metric.status()));
        boolean vectorExecuted = metrics.stream().anyMatch(metric -> metric.channel().endsWith("vector")
                && "COMPLETED".equals(metric.status()));
        int effectiveKeywordCount = numberValue(session.fusionDiagnostics().get("keywordEffectiveCount"));
        int effectiveVectorCount = numberValue(session.fusionDiagnostics().get("vectorEffectiveCount"));
        if (!session.fusionDiagnostics().containsKey("keywordEffectiveCount")) {
            Set<String> keywordRefs = new LinkedHashSet<>();
            Set<String> vectorRefs = new LinkedHashSet<>();
            for (ChunkSearchService.DocumentRanking ranking : session.rankings()) {
                ranking.lexical().forEach(hit -> keywordRefs.add(hit.hit().documentId() + ":"
                        + hit.hit().ingestionId() + ":" + hit.hit().chunkIndex()));
                ranking.vector().stream().filter(ChunkSearchService.RankedChunk::includedInFusion)
                        .forEach(hit -> vectorRefs.add(hit.hit().documentId() + ":"
                                + hit.hit().ingestionId() + ":" + hit.hit().chunkIndex()));
            }
            effectiveKeywordCount = keywordRefs.size();
            effectiveVectorCount = vectorRefs.size();
        }
        boolean keywordHits = effectiveKeywordCount > 0;
        boolean vectorHits = effectiveVectorCount > 0;
        String mode = fusedCandidates.isEmpty() ? "NO_RESULT"
                : keywordHits && vectorHits ? "HYBRID" : keywordHits ? "KEYWORD_ONLY"
                : vectorHits ? "VECTOR_ONLY" : "NO_RESULT";
        List<String> failures = new ArrayList<>(session.failures());
        String embeddingStatus = safeEmbeddingStatus(session);
        if (embeddingStatus.equals("NOT_CONFIGURED")) failures.add("EMBEDDING_NOT_CONFIGURED");
        if (embeddingStatus.equals("FAILED"))
            failures.add("QUERY_EMBEDDING_FAILED:" + java.util.Objects.toString(
                    session.embeddingFailureType(), "UNKNOWN"));
        metrics.stream().filter(metric -> "FAILED".equals(metric.status())).forEach(metric ->
                failures.add(metric.channel() + "_FAILED:" + java.util.Objects.toString(metric.reason(), "UNKNOWN")));
        boolean degraded = embeddingStatus.equals("FAILED")
                || embeddingStatus.equals("NOT_CONFIGURED")
                || metrics.stream().anyMatch(metric -> "FAILED".equals(metric.status()));
        event.put("retrievalMode", mode);
        event.put("degraded", degraded);
        event.put("degradationReasons", failures);
        event.put("embeddingStatus", embeddingStatus);
        event.put("embeddingFailureType", session.embeddingFailureType());
        event.put("embeddingCallCount", session.embeddingCallCount());
        event.put("esRequestCount", metrics.stream().mapToInt(ChunkSearchService.ChannelMetric::esRequestCount)
                .sum());
        event.put("keywordCandidateCount", metrics.stream().filter(metric -> metric.channel().endsWith("keyword"))
                .mapToInt(ChunkSearchService.ChannelMetric::count).sum());
        event.put("vectorCandidateCount", metrics.stream().filter(metric -> metric.channel().endsWith("vector"))
                .mapToInt(ChunkSearchService.ChannelMetric::count).sum());
        event.put("vectorEffectiveCandidateCount", effectiveVectorCount);
        event.put("keywordEffectiveCandidateCount", effectiveKeywordCount);
        event.put("fusedCandidateCount", fusedCandidates.size());
        event.put("vectorChangedTopK", Boolean.TRUE.equals(session.fusionDiagnostics().get("vectorChangedTopK")));
        event.put("fusionDiagnostics", session.fusionDiagnostics());
        event.put("vectorFallback", vectorFallback);
        event.put("retrievalDurationMs", Math.max(0,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - session.startedNanos())));
        event.put("globalKeywordExecuted", global != null && global.metric(false) != null
                && global.metric(false).esRequestCount() > 0);
        event.put("globalVectorExecuted", global != null && global.metric(true) != null
                && global.metric(true).esRequestCount() > 0);
        event.put("keywordQueryExecuted", keywordExecuted);
        event.put("vectorQueryExecuted", vectorExecuted);
        event.values().removeIf(java.util.Objects::isNull);
        return event;
    }

    private int numberValue(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private VectorRetrievalSettings currentVectorRetrievalSettings() {
        VectorRetrievalSettings settings = search.vectorSettings();
        return settings == null ? VectorRetrievalSettings.defaults() : settings;
    }

    private String safeEmbeddingStatus(ChunkSearchService.AnswerSearchSession session) {
        String status = session.embeddingStatus();
        if (status != null) return status;
        return session.embeddingConfigured() ? session.embeddingFailed() ? "FAILED" : "SUCCESS"
                : "NOT_CONFIGURED";
    }

    private List<ChunkSearchHit> searchSelectedDocuments(String query, List<DocumentProfileHit> profiles,
            int size, Map<String, String> metadataFilters,
            ChunkSearchService.AnswerSearchSession answerSearch) {
        if (profiles.isEmpty()) return List.of();
        long startedNanos = System.nanoTime();
        List<ChunkSearchRequest> requests = profiles.stream().map(profile -> new ChunkSearchRequest(query,
                profile.documentId(), profile.documentVersion(), 0, size, metadataFilters)).toList();
        List<List<ChunkSearchHit>> perDocument = answerSearch.searchAll(requests);
        List<ChunkSearchHit> merged = new ArrayList<>();
        for (int position = 0; position < size && merged.size() < size * 2; position++) {
            for (List<ChunkSearchHit> hits : perDocument) {
                if (position < hits.size() && merged.size() < size * 2) merged.add(hits.get(position));
            }
        }
        List<ChunkSearchHit> result = List.copyOf(merged);
        logger.info("Selected document chunk retrieval batch completed: documentCount={}, queryCharacters={}, "
                        + "candidateCount={}, returnedCount={}, batchElapsedMs={}",
                profiles.size(), query.length(), perDocument.stream().mapToInt(List::size).sum(), result.size(),
                elapsedMs(startedNanos));
        return result;
    }

    private List<DocumentProfileHit> searchProfiles(String query, int size, String documentId,
            Map<String, String> metadataFilters, List<String> scopeIds) {
        int boundedSize = Math.max(1, Math.min(20, size));
        if (scopeIds == null) return metadataFilters.isEmpty()
                ? documentId == null ? profileSearch.searchDocumentProfiles(query, boundedSize)
                        : profileSearch.searchDocumentProfiles(query, boundedSize, documentId)
                : profileSearch.searchDocumentProfiles(query, boundedSize, documentId, metadataFilters);
        return profileSearch.searchDocumentProfiles(query, boundedSize, documentId, metadataFilters, scopeIds);
    }

    private List<DocumentProfileHit> searchMetadata(int size, String documentId,
            Map<String, String> filters, List<String> scopeIds) {
        return scopeIds == null ? profileSearch.searchDocumentProfilesByMetadata(size, documentId, filters)
                : profileSearch.searchDocumentProfilesByMetadata(size, documentId, filters, scopeIds);
    }

    private List<DocumentProfileHit> searchMetadataTerms(int size, String documentId,
            Map<String, List<String>> terms, List<String> scopeIds) {
        return scopeIds == null ? profileSearch.searchDocumentProfilesByMetadataTerms(size, documentId, terms)
                : profileSearch.searchDocumentProfilesByMetadataTerms(size, documentId, terms, scopeIds);
    }

    /** Runs independent candidate queries concurrently, then reports and merges them in declared priority order. */
    private Map<String, List<DocumentProfileHit>> searchCandidatePaths(List<CandidateLookup> lookups,
            List<String> failures, Consumer<Map<String, Object>> onProgress) {
        List<java.util.concurrent.CompletableFuture<CandidateLookupResult>> futures = new ArrayList<>();
        for (CandidateLookup lookup : lookups) {
            try {
                futures.add(searchExecutors.search(() -> executeCandidateLookup(lookup)));
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                // Saturation must not silently drop a recall path; run it on the coordinating request thread.
                futures.add(java.util.concurrent.CompletableFuture.completedFuture(
                        executeCandidateLookup(lookup)));
            }
        }
        Map<String, List<DocumentProfileHit>> results = new LinkedHashMap<>();
        for (int index = 0; index < futures.size(); index++) {
            CandidateLookup lookup = lookups.get(index);
            CandidateLookupResult result;
            try {
                result = futures.get(index).join();
            } catch (java.util.concurrent.CompletionException exception) {
                Throwable cause = exception.getCause() == null ? exception : exception.getCause();
                result = new CandidateLookupResult(lookup.path(), List.of(), cause);
            }
            if (result.failure() == null) {
                results.put(result.path(), result.profiles());
                onProgress.accept(Map.of("step", "candidate_path_result", "path", result.path(),
                        "status", result.profiles().isEmpty() ? "NO_MATCH" : "EXECUTED",
                        "candidateLimit", lookup.limit(),
                        "rawCandidateCount", result.rawCandidateCount(),
                        "limitReached", result.rawCandidateCount() >= lookup.limit(),
                        "candidates", result.profiles()));
                logger.info("Document candidate path completed: requestId={}, path={}, candidateCount={}, elapsedMs={}",
                        MDC.get("requestId"), result.path(), result.profiles().size(), result.elapsedMs());
            } else {
                failures.add(result.path());
                logger.error("Document candidate retrieval path failed: requestId={}, path={}, exceptionType={}, "
                                + "elapsedMs={}", MDC.get("requestId"), result.path(),
                        result.failure().getClass().getSimpleName(), result.elapsedMs(), result.failure());
                onProgress.accept(Map.of("step", "document_candidate_search_failed",
                        "message", "A document candidate retrieval path failed", "path", result.path(),
                        "exceptionType", result.failure().getClass().getSimpleName()));
                results.put(result.path(), List.of());
            }
        }
        return results;
    }

    private CandidateLookupResult executeCandidateLookup(CandidateLookup lookup) {
        long started = System.nanoTime();
        try {
            List<DocumentProfileHit> found = lookup.operation().get();
            int rawCandidateCount = found == null ? 0 : found.size();
            if (found != null && documentScopes != null) found = found.stream().filter(profile ->
                    documents.findDocument(profile.documentId())
                            .map(document -> document.currentIngestionId() != null
                                    && document.currentIngestionId().equals(profile.documentVersion()))
                            .orElse(false)).toList();
            return new CandidateLookupResult(lookup.path(), found == null ? List.of() : found, null,
                    elapsedMs(started), rawCandidateCount);
        } catch (RuntimeException failure) {
            return new CandidateLookupResult(lookup.path(), List.of(), failure, elapsedMs(started), 0);
        }
    }

    private long elapsedMs(long startedNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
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

    private record DirectSourceSelection(List<ChunkSearchHit> sources, List<Map<String, Object>> excluded) {}

    private record VectorFallbackDecision(boolean triggered, List<ChunkSearchHit> candidates,
            Set<String> references, Map<String, Object> trace) {}

    private record PreparedAnswer(ResolvedModel model, String question, String context,
            List<ChunkSearchHit> sources, boolean documentEvidenceRequired, String clarificationAnswer,
            boolean retrievalFailed, boolean directEvidence, Set<String> vectorFallbackReferences) {}

    private static final class SearchTestCollector {
        private final List<Map<String, Object>> stages = new ArrayList<>();
        private List<String> scopeIds;
        private String retrievalQuestion;
        private List<ChunkSearchHit> candidates = List.of();
        private List<ChunkSearchHit> sources = List.of();
        private List<DocumentProfileHit> selectedProfiles = List.of();
        private ChunkSearchService.AnswerSearchSession session;
        private EvidenceSufficiency evidenceStatus = EvidenceSufficiency.INSUFFICIENT;
        private int expansionCount;
        private boolean assessmentExecuted;
        private boolean technicalFailure;
        private EvidenceProcessingMode evidenceMode = EvidenceProcessingMode.REVIEWED;
    }

    private record CandidateLookup(String path, java.util.function.Supplier<List<DocumentProfileHit>> operation,
            int limit) {}
    private record CandidateLookupResult(String path, List<DocumentProfileHit> profiles, Throwable failure,
            long elapsedMs, int rawCandidateCount) {
        private CandidateLookupResult(String path, List<DocumentProfileHit> profiles, Throwable failure) {
            this(path, profiles, failure, 0, 0);
        }
    }

    private final class TraceRun {
        private final Long userId;
        private final ChatRequest request;
        private final Consumer<Map<String, Object>> downstream;
        private final String requestId = UUID.randomUUID().toString();
        private final String startedAt = Instant.now().toString();
        private final TraceEventTiming timing = new TraceEventTiming();
        private final String previousRequestId = MDC.get("requestId");
        private final List<String> accessDocumentIds;
        private String currentStep = "started";
        private final List<Map<String, Object>> steps = new ArrayList<>();

        private TraceRun(Long userId, ChatRequest request, Consumer<Map<String, Object>> downstream) {
            this.userId = userId;
            this.request = request;
            this.downstream = downstream;
            this.accessDocumentIds = userId == null || documentScopes == null ? List.of()
                    : documentScopes.resolve(userId, null, null, null);
            MDC.put("requestId", requestId);
        }

        private void emit(Map<String, Object> event) {
            Map<String, Object> step = new LinkedHashMap<>(event);
            step.put("requestId", requestId);
            Map<String, Object> snapshot = timing.enrich(step);
            currentStep = String.valueOf(snapshot.get("step"));
            steps.add(snapshot);
            logger.info("Chat progress: requestId={}, step={}, elapsedMs={}, durationMs={}, eventIntervalMs={}, route={}, "
                            + "provisionalRoute={}, mode={}, modelPurpose={}, provider={}, modelId={}, "
                            + "reason={}, decisionSummary={}, "
                            + "summarySearchEnabled={}, hasRetrievalQuery={}, retrievalQueryLength={}, "
                            + "turnCount={}, totalTurns={}, candidateCount={}, candidateLimit={}, "
                            + "summaryCandidateCount={}, metadataCandidateCount={}, mergedCandidateCount={}, "
                            + "selectedCount={}, "
                            + "sourceCount={}, evidenceStatus={}, documentEvidenceRequired={}, "
                            + "expansionCount={}, queryLength={}, "
                            + "metadataFilterFields={}, documentIds={}, chunkRefs={}, answerLength={}, "
                            + "evidenceDetails={}",
                    requestId, currentStep, snapshot.get("elapsedMs"), snapshot.get("durationMs"),
                    snapshot.get("eventIntervalMs"),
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
                    snapshot.getOrDefault("answerLength", "-"), evidenceLogDetails(snapshot));
            downstream.accept(snapshot);
        }

        private void save(String status, String error) {
            if (request == null) return;
            if (userId != null) {
                currentStep = "saving_trace";
                logger.info("Chat trace save started: requestId={}, status={}", requestId, status);
                traces.save(userId, request.conversationId(), new ChatTraceService.Trace(requestId,
                        request.question(), status, startedAt, Instant.now().toString(), steps, error,
                        accessDocumentIds, documentScopes != null));
                logger.info("Chat trace saved: requestId={}, status={}, stepCount={}",
                        requestId, status, steps.size());
            }
            logger.info("Chat request finished: requestId={}, status={}, elapsedMs={}, stepCount={}",
                    requestId, status, timing.elapsedMs(), steps.size());
        }

        private Map<String, Object> evidenceLogDetails(Map<String, Object> snapshot) {
            String step = String.valueOf(snapshot.getOrDefault("step", ""));
            List<String> keys = switch (step) {
                case "global_keyword", "global_vector", "scoped_keyword", "scoped_vector" -> List.of(
                        "channel", "scope", "documentId", "documentVersion", "status", "esCalled",
                        "authorizedDocumentVersions", "authorizedScopeCount", "authorizedScopeTruncated",
                        "esRequestCount", "requestSize", "count", "deduplicatedCount", "totalHits",
                        "totalHitsRelation", "durationMs", "k", "numCandidates", "reason", "degraded",
                        "hits", "hitDetailsTruncated");
                case "query_embedding" -> List.of("status", "modelId", "provider", "vectorDimensions", "durationMs",
                        "queueWaitMs",
                        "embeddingCallCount", "sharedRequestResult", "degraded", "reason");
                case "retrieval_fusion" -> List.of("beforeCount", "afterCount", "duplicatesRemoved",
                        "evidenceCandidateCount", "globalOutsideSelectedCount", "diagnostics");
                case "retrieval_summary" -> List.of("retrievalMode", "degraded", "degradationReasons",
                        "embeddingStatus", "embeddingFailureType", "embeddingCallCount", "esRequestCount",
                        "keywordCandidateCount", "keywordEffectiveCandidateCount", "vectorCandidateCount",
                        "vectorEffectiveCandidateCount", "fusedCandidateCount", "vectorChangedTopK",
                        "retrievalDurationMs", "globalKeywordExecuted", "globalVectorExecuted",
                        "keywordQueryExecuted", "vectorQueryExecuted", "fusionDiagnostics", "vectorFallback");
                case "vector_fallback" -> List.of("enabled", "eligible", "triggered", "reason",
                        "normalThreshold", "fallbackThreshold", "fallbackTopK", "normalCandidateCount",
                        "rawVectorCandidateCount", "uniqueVectorCandidateCount",
                        "eligibleFallbackCandidateCount", "recoveredCandidateCount", "rejectedCandidateCount",
                        "sourceRejectedCandidateCount", "selectedReferences", "candidates",
                        "candidateDetailsTruncated");
                case "evidence_needs" -> List.of("needCount", "needIds");
                case "evidence_candidate_input" -> List.of("index", "documentId", "ingestionId", "chunkIndex",
                        "originalLength", "inputLength", "truncated", "association", "targetInSource",
                        "targetInInput", "ranges");
                case "evidence_validation" -> List.of("coverageStatus", "supportedNeedIds", "uncoveredNeedIds",
                        "validatedReferences", "uncertainReferences", "candidateNeedCoverage",
                        "modelSuggestedSufficiency",
                        "finalEvidenceReferences", "evidenceAssessmentCalls");
                case "evidence_recovery", "evidence_recovery_completed" -> List.of("reason", "missingNeedIds",
                        "candidateCount", "status", "evidenceAssessmentCalls");
                default -> List.of();
            };
            Map<String, Object> details = new LinkedHashMap<>();
            if ("evidence_mode".equals(step)) {
                for (String key : List.of("mode", "message")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("evidence_candidate_snapshot".equals(step)) {
                for (String key : List.of("mode", "candidateCount", "fingerprint", "candidates")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("evidence_assessment_skipped".equals(step)) {
                for (String key : List.of("mode", "reason", "evidenceModelCalls")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("answer_context_sources".equals(step)) {
                for (String key : List.of("mode", "candidateCount", "sourceCount", "sources", "excluded",
                        "fingerprint")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("model_call_plan".equals(step)) {
                for (String key : List.of("mode", "evidenceModelCalls", "finalAnswerModelCalls")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("final_answer_model_call".equals(step)) {
                for (String key : List.of("mode", "callCount", "modelId")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("answer_citation_mapping".equals(step)) {
                for (String key : List.of("mode", "providedSourceCount", "citedSourceCount",
                        "providedReferences", "citedSources", "invalidCitationNumbers")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            } else if ("vector_fallback".equals(step)) {
                for (String key : List.of("enabled", "eligible", "triggered", "reason", "normalThreshold",
                        "fallbackThreshold", "fallbackTopK", "normalCandidateCount", "rawVectorCandidateCount",
                        "uniqueVectorCandidateCount", "eligibleFallbackCandidateCount",
                        "recoveredCandidateCount", "rejectedCandidateCount", "sourceRejectedCandidateCount",
                        "selectedReferences", "candidates", "candidateDetailsTruncated")) {
                    Object value = snapshot.get(key);
                    if (value != null) details.put(key, value);
                }
            }
            for (String key : keys) {
                Object value = snapshot.get(key);
                if (value != null) details.put(key, value);
            }
            if ("evidence_needs".equals(step) && snapshot.get("needs") instanceof List<?> needs) {
                details.put("needCount", needs.size());
                details.put("needIds", needs.stream().filter(Map.class::isInstance)
                        .map(Map.class::cast).map(need -> need.get("id"))
                        .filter(java.util.Objects::nonNull).toList());
            }
            return Map.copyOf(details);
        }

        private void saveFailure(RuntimeException failure) {
            String message = failure.getMessage();
            if (message != null) {
                message = message.replaceAll("[\\r\\n\\t]", " ");
                if (message.length() > 180) message = message.substring(0, 180);
            }
            if (failure instanceof EmbeddingException) {
                // EmbeddingService 已输出脱敏异常链；不把底层 HTTP/TLS 异常消息和请求地址重复写入日志。
                logger.error("Chat request failed: requestId={}, step={}, elapsedMs={}, "
                                + "exceptionType={}, rootCauseType={}, message={}",
                        requestId, currentStep, timing.elapsedMs(),
                        failure.getClass().getSimpleName(), rootCauseType(failure),
                        message == null ? "-" : message);
            } else {
                logger.error("Chat request failed: requestId={}, step={}, elapsedMs={}, "
                                + "exceptionType={}, rootCauseType={}, message={}",
                        requestId, currentStep, timing.elapsedMs(),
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
