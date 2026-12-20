package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class ChatServiceTest {
    private final ChunkSearchService search = mock(ChunkSearchService.class);
    private final ChunkSearchService.AnswerSearchSession answerSearch =
            mock(ChunkSearchService.AnswerSearchSession.class);
    private final ModelSelectionResolver models = mock(ModelSelectionResolver.class);
    private final ChatCompletionClient completion = mock(ChatCompletionClient.class);
    private final ConversationHistoryService history = mock(ConversationHistoryService.class);
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final ChatTraceService traces = mock(ChatTraceService.class);
    private final ElasticsearchChunkSearch profileSearch = mock(ElasticsearchChunkSearch.class);
    private final ChatService service = new ChatService(search, models, completion, history,
            documents, traces, profileSearch);

    @BeforeEach
    void defaultDocumentRoute() {
        org.mockito.Mockito.lenient().when(search.answerSearchSession(any())).thenReturn(answerSearch);
        org.mockito.Mockito.lenient().when(search.vectorSettings()).thenReturn(VectorRetrievalSettings.defaults());
        org.mockito.Mockito.lenient().when(answerSearch.vectorFallbackCandidates(anyList(), anyBoolean(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                        new ChunkSearchService.VectorFallbackResult(0, 0, 0, 0, 0, List.of(), List.of()));
        org.mockito.Mockito.lenient().when(answerSearch.search(any()))
                .thenAnswer(invocation -> search.searchForAnswer(invocation.getArgument(0)));
        org.mockito.Mockito.lenient().when(answerSearch.searchAll(any()))
                .thenAnswer(invocation -> ((List<ChunkSearchRequest>) invocation.getArgument(0)).stream()
                        .map(request -> answerSearch.search(request)).toList());
        org.mockito.Mockito.lenient().when(completion.route(any(), any(), any()))
                .thenAnswer(invocation -> new ChatRoutingDecision(ChatRoute.DOCUMENT,
                        invocation.getArgument(1), "Document facts requested", null));
        org.mockito.Mockito.lenient().when(profileSearch.searchDocumentProfiles(any(), eq(5)))
                .thenReturn(List.of(new DocumentProfileHit("doc", "test-document.txt",
                        "Test document profile", 1.0)));
        org.mockito.Mockito.lenient().when(profileSearch.searchDocumentProfiles(any(), eq(5), any()))
                .thenAnswer(invocation -> List.of(new DocumentProfileHit(invocation.getArgument(2),
                        "test-document.txt", "Test document profile", 1.0)));
        org.mockito.Mockito.lenient().when(profileSearch.searchDocumentProfiles(any(), eq(5), any(), any()))
                .thenAnswer(invocation -> List.of(new DocumentProfileHit(
                        invocation.getArgument(2) == null ? "doc" : invocation.getArgument(2),
                        "test-document.txt", "Test document profile", 1.0)));
        org.mockito.Mockito.lenient().when(profileSearch.searchDocumentProfilesByMetadataTerms(
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.nullable(String.class), any()))
                .thenReturn(List.of());
        org.mockito.Mockito.lenient().when(completion.assessDocuments(any(), any(), any()))
                .thenAnswer(invocation -> {
                    List<DocumentProfileHit> profiles = invocation.getArgument(2);
                    return profiles == null ? List.of() : profiles.stream()
                            .map(profile -> new ChatCompletionClient.DocumentJudgment(profile, true, "Test fixture"))
                            .toList();
                });
        org.mockito.Mockito.lenient().when(completion.assessSources(any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    List<ChunkSearchHit> candidates = invocation.getArgument(2);
                    return candidates == null ? List.of() : candidates.stream().map(this::accept).toList();
                });
        org.mockito.Mockito.lenient().when(completion.assessSources(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(invocation -> completion.assessSources(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
        org.mockito.Mockito.lenient().when(completion.assessSources(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(EvidenceObligations.class)))
                .thenAnswer(invocation -> {
                    List<ChatCompletionClient.SourceJudgment> values = completion.assessSources(
                            invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2),
                            invocation.getArgument(3), invocation.getArgument(4));
                    EvidenceObligations needs = invocation.getArgument(5);
                    if (values == null) return List.of();
                    List<String> needIds = needs.needs().stream().map(EvidenceObligations.Need::id).toList();
                    return values.stream().map(value -> {
                        if (!value.accepted()) return value;
                        List<String> supported = value.supportedNeedIds().isEmpty()
                                ? needIds : value.supportedNeedIds();
                        Map<String, String> coverage = new java.util.LinkedHashMap<>(value.needCoverage());
                        needs.needs().stream().filter(EvidenceObligations.Need::open)
                                .filter(need -> supported.contains(need.id()))
                                .forEach(need -> coverage.putIfAbsent(need.id(), "COMPLETE"));
                        return new ChatCompletionClient.SourceJudgment(value.hit(), true, value.reason(),
                                value.sufficiency(), value.identityAssessment(), value.modelSelected(),
                                value.recovered(), supported, value.structured(), value.modelSufficiency(),
                                value.uncertainNeedIds(), value.relationJudgments(), coverage);
                    }).toList();
                });
        org.mockito.Mockito.lenient().when(completion.assessSources(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(invocation -> completion.assessSources(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3),
                        invocation.getArgument(4), invocation.getArgument(5)));
        org.mockito.Mockito.lenient().when(completion.assessSources(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.anySet(), any()))
                .thenAnswer(invocation -> completion.assessSources(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3),
                        invocation.getArgument(4), invocation.getArgument(5), invocation.getArgument(6)));
        org.mockito.Mockito.lenient().when(completion.requiresDocumentEvidence(any(), any(), any()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.NOT_REQUIRED);
    }

    @Test
    void runsIndependentSummaryCandidateQueriesConcurrentlyAndMergesInDeclaredOrder() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(2, 8, 1, 8);
        try {
            String question = "Compare these materials";
            String rewritten = "Compare the source materials";
            ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                    "answer-model", "secret", "account", null);
            DocumentProfileHit rewrittenProfile = new DocumentProfileHit("rewritten-doc", "v1", "first.txt",
                    "first summary", "", "GENERATED", "FULL", 1.0);
            DocumentProfileHit originalProfile = new DocumentProfileHit("original-doc", "v2", "second.txt",
                    "second summary", "", "GENERATED", "FULL", 0.8);
            when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
            when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                    ChatRoute.DOCUMENT, rewritten, "Document facts requested", null));
            CountDownLatch bothProfileQueriesStarted = new CountDownLatch(2);
            when(profileSearch.searchDocumentProfiles(eq(rewritten), eq(5))).thenAnswer(invocation -> {
                bothProfileQueriesStarted.countDown();
                assertThat(bothProfileQueriesStarted.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(rewrittenProfile);
            });
            when(profileSearch.searchDocumentProfiles(eq(question), eq(5))).thenAnswer(invocation -> {
                bothProfileQueriesStarted.countDown();
                assertThat(bothProfileQueriesStarted.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(originalProfile);
            });
            when(completion.assessDocuments(eq(model), eq(rewritten), any())).thenAnswer(invocation -> {
                List<DocumentProfileHit> profiles = invocation.getArgument(2);
                assertThat(profiles).containsExactly(rewrittenProfile, originalProfile);
                return profiles.stream().map(profile -> new ChatCompletionClient.DocumentJudgment(
                        profile, true, "fixture")).toList();
            });
            ChatService concurrent = new ChatService(search, models, completion, history, documents, traces,
                    profileSearch, MetadataFieldRegistry.defaults(), executors);

            concurrent.ask(new ChatRequest(question, null, null, null, null));

            verify(profileSearch).searchDocumentProfiles(rewritten, 5);
            verify(profileSearch).searchDocumentProfiles(question, 5);
            verify(completion).assessDocuments(eq(model), eq(rewritten), any());
        } finally {
            executors.shutdown();
        }
    }

    @Test
    void historyOnlyQuestionSkipsDocumentSearchAndAnswersFromSelectedHistory() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        var turns = List.of(new ConversationHistoryService.Turn("你好", "你好！"),
                new ConversationHistoryService.Turn("李二龙是谁？", "他是开发工程师。"));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(history.recent(7L, null)).thenReturn(turns);
        when(history.totalTurns(7L, null)).thenReturn(12L);
        when(profileSearch.searchDocumentProfiles("我上边问了几个问题？", 5)).thenReturn(List.of());
        when(completion.assessHistory(model, "我上边问了几个问题？", turns))
                .thenReturn(turns.stream().map(this::acceptHistory).toList());
        when(completion.route(model, "我上边问了几个问题？", turns)).thenReturn(
                new ChatRoutingDecision(ChatRoute.HISTORY, null, "Asks about previous questions", null));
        when(completion.complete(eq(model), eq("我上边问了几个问题？"),
                contains("Total completed turns in this conversation: 12"), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("你问了 12 个问题。");

        ChatResponse response = service.ask(new ChatRequest("我上边问了几个问题？", null,
                null, null, null), 7L);

        assertThat(response.answer()).isEqualTo("你问了 12 个问题。");
        assertThat(response.sources()).isEmpty();
        verify(completion).route(model, "我上边问了几个问题？", turns);
        verify(profileSearch, never()).searchDocumentProfiles(any(), org.mockito.ArgumentMatchers.anyInt());
        verify(profileSearch, never()).searchDocumentProfilesByMetadata(org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(profileSearch, never()).searchDocumentProfilesByMetadataTerms(org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(search, never()).searchForAnswer(any());
        verify(completion).assessHistory(model, "我上边问了几个问题？", turns);
    }

    @Test
    void historyTraceDistinguishesStoredTurnsFromPermissionFilteredTurnsAndCorrelatesConversationKey() {
        String conversationId = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        String question = "Hello";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ChunkSearchHit source = new ChunkSearchHit("restricted-doc", "ingestion", "policy.txt", "TEXT", 0,
                "Prior document passage", 0, 22, List.of(), 1.0);
        ConversationHistoryService.Turn prior = new ConversationHistoryService.Turn("Earlier question",
                "Earlier answer", List.of(new HistoricalSource(1, true, null, source)), true);
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(search, models, completion, history, documents, traces, profileSearch,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(history.recent(7L, conversationId)).thenReturn(List.of(prior));
        when(history.totalTurns(7L, conversationId)).thenReturn(5L);
        when(scopes.resolve(7L, null, null, null)).thenReturn(List.of());
        when(completion.route(model, question, List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL, question, "General greeting", null));
        when(completion.complete(eq(model), eq(question), any(), anyDouble(), isNull())).thenReturn("Hello");
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);

        scoped.ask(new ChatRequest(question, null, null, null, null, ChatMode.CHAT,
                conversationId, null, null), 7L);

        verify(completion).route(model, question, List.of());
        verify(traces).save(eq(7L), eq(conversationId), trace.capture());
        Map<String, Object> loaded = trace.getValue().steps().stream()
                .filter(step -> "history_loaded".equals(step.get("step"))).findFirst().orElseThrow();
        Map<String, Object> saved = trace.getValue().steps().stream()
                .filter(step -> "conversation_saved".equals(step.get("step"))).findFirst().orElseThrow();
        assertThat(loaded).containsEntry("turnCount", 0).containsEntry("totalTurns", 5L)
                .containsEntry("storedTurnCount", 1).containsEntry("excludedTurnCount", 1)
                .containsEntry("conversationIdPresent", true).containsEntry("loadedTurnCount", 0)
                .containsEntry("conversationIdSource", "REQUEST")
                .containsEntry("requestConversationIdFingerprint",
                        ConversationDiagnostics.conversationFingerprint(conversationId))
                .containsEntry("resolvedConversationIdFingerprint",
                        ConversationDiagnostics.conversationFingerprint(conversationId))
                .containsEntry("userIdFingerprint", ConversationDiagnostics.userFingerprint(7L));
        assertThat(saved).containsEntry("conversationIdPresent", true)
                .containsEntry("conversationKeyFingerprint", loaded.get("conversationKeyFingerprint"))
                .containsEntry("historySaveSuccess", true)
                .containsEntry("requestConversationIdFingerprint", loaded.get("requestConversationIdFingerprint"))
                .containsEntry("userIdFingerprint", loaded.get("userIdFingerprint"));
    }

    @Test
    void selectedHistoryAnswersIndependentlyWhenRouterAlsoMarksKnowledgeBaseRequiredInSyncAndStream() {
        String question = "Who is responsible for the device?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ConversationHistoryService.Turn remembered = new ConversationHistoryService.Turn(
                "The user stated that the Northwind device is maintained by the night operations team.",
                "I will remember that statement.");
        List<ConversationHistoryService.Turn> turns = List.of(remembered);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(history.recent(7L, null)).thenReturn(turns);
        when(history.totalTurns(7L, null)).thenReturn(1L);
        when(completion.route(model, question, turns)).thenReturn(new ChatRoutingDecision(
                ChatRoute.HISTORY, question, "The relevant fact was stated in prior conversation", null,
                java.util.Map.of(), false, KnowledgeBaseSearchIntent.REQUIRED));
        when(completion.assessHistory(model, question, turns)).thenReturn(List.of(acceptHistory(remembered)));
        when(completion.complete(eq(model), eq(question), contains(remembered.question()), eq(0.2),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(
                        "The prior conversation says the night operations team maintains it.");
        org.mockito.Mockito.doAnswer(invocation -> {
            String context = invocation.getArgument(2);
            assertThat(context).contains(remembered.question());
            ((java.util.function.Consumer<String>) invocation.getArgument(5))
                    .accept("The night operations team maintains it.");
            return null;
        }).when(completion).stream(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull(), any(), any());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);
        List<String> streamed = new ArrayList<>();
        List<java.util.Map<String, Object>> steps = new ArrayList<>();
        service.stream(new ChatRequest(question, null, null, null, null), 7L, ignored -> {},
                streamed::add, steps::add);

        assertThat(response.answer()).contains("night operations team");
        assertThat(response.sources()).isEmpty();
        assertThat(String.join("", streamed)).contains("night operations team");
        assertThat(steps.stream().filter(step -> "retrieval_plan".equals(step.get("step"))).findFirst()
                .orElseThrow()).containsEntry("summarySearchEnabled", false)
                .containsEntry("reason", "HISTORY_ONLY_ROUTE");
        assertThat(steps.stream().filter(step -> "route_selected".equals(step.get("step"))).findFirst()
                .orElseThrow()).containsEntry("route", "HISTORY")
                .containsEntry("documentEvidenceRequired", false);
        verify(profileSearch, never()).searchDocumentProfiles(any(), org.mockito.ArgumentMatchers.anyInt());
        verify(profileSearch, never()).searchDocumentProfilesByMetadataTerms(
                org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(completion, never()).assessDocuments(any(), any(), any());
        verify(completion, never()).requiresDocumentEvidence(any(), any(), any());
        verify(search, never()).searchForAnswer(any());
        verify(completion).complete(eq(model), eq(question), contains(remembered.question()), eq(0.2),
                org.mockito.ArgumentMatchers.isNull());
        verify(completion).stream(eq(model), eq(question), contains(remembered.question()), eq(0.2),
                org.mockito.ArgumentMatchers.isNull(), any(), any());
    }

    @Test
    void explicitDocumentModeDoesNotMixAcceptedHistoryIntoDocumentAnswer() {
        String question = "According to the equipment guide, how is the Northwind device maintained?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ConversationHistoryService.Turn remembered = new ConversationHistoryService.Turn(
                "The Northwind device is maintained by the night operations team.", "I will remember that.");
        List<ConversationHistoryService.Turn> turns = List.of(remembered);
        ChunkSearchHit passage = new ChunkSearchHit("doc", "ing", "guide.txt", "TEXT", 0,
                "The Northwind device is maintained by the day operations team.", 0, 65, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(history.recent(7L, null)).thenReturn(turns);
        when(history.totalTurns(7L, null)).thenReturn(1L);
        when(completion.route(model, question, turns)).thenReturn(new ChatRoutingDecision(
                ChatRoute.HISTORY, question, "History reference", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED));
        when(completion.assessHistory(model, question, turns)).thenReturn(List.of(acceptHistory(remembered)));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(
                new DocumentProfileHit("doc", "guide.txt", "Northwind maintenance guide", 1.0)));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.complete(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull())).thenReturn("The guide says the day operations team maintains it.[1]");
        ArgumentCaptor<String> answerContext = ArgumentCaptor.forClass(String.class);

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null,
                ChatMode.DOCUMENT), 7L);

        assertThat(response.sources()).containsExactly(passage);
        verify(completion).complete(eq(model), eq(question), answerContext.capture(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull());
        assertThat(answerContext.getValue()).contains(passage.content())
                .doesNotContain("Conversation history", remembered.question(), "night operations team");
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        assertThat(trace.getValue().steps().stream().filter(step -> "route_selected".equals(step.get("step")))
                .findFirst().orElseThrow()).containsEntry("route", "DOCUMENT");
    }

    @Test
    void historyRouteWithoutAcceptedTurnsStillRequiresItsRequestedEvidence() {
        String question = "What was stated about the Northwind device?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ConversationHistoryService.Turn unrelated = new ConversationHistoryService.Turn(
                "The Southridge device uses a blue indicator.", "Understood.");
        List<ConversationHistoryService.Turn> turns = List.of(unrelated);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(history.recent(7L, null)).thenReturn(turns);
        when(history.totalTurns(7L, null)).thenReturn(1L);
        when(completion.route(model, question, turns)).thenReturn(new ChatRoutingDecision(
                ChatRoute.HISTORY, question, "Conversation source requested", null, java.util.Map.of(),
                true, KnowledgeBaseSearchIntent.REQUIRED));
        when(completion.assessHistory(model, question, turns)).thenReturn(List.of(
                new ChatCompletionClient.HistoryJudgment(unrelated, false, "Different subject")));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(eq(question), eq(5),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(eq(question), eq(10),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);

        assertThat(response.answer()).contains("I could not find supporting information in the uploaded documents");
        assertThat(response.sources()).isEmpty();
        verify(profileSearch).searchDocumentProfiles(eq(question), eq(5));
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void usesConfiguredRoutingModelAndReportsActualStreamSteps() {
        ResolvedModel answer = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ResolvedModel routing = new ResolvedModel(ModelPurpose.ROUTING, ModelProvider.CLOUDFLARE,
                "routing-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answer));
        when(models.resolve(ModelPurpose.ROUTING)).thenReturn(Optional.of(routing));
        when(completion.route(routing, "你好", List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL, null, "Greeting", null));
        when(profileSearch.searchDocumentProfiles("你好", 5)).thenReturn(List.of());
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<String> onToken = invocation.getArgument(5);
            onToken.accept("你好！");
            return null;
        }).when(completion).stream(eq(answer), eq("你好"), eq(""), eq(0.2), org.mockito.ArgumentMatchers.isNull(), any(), any());
        List<java.util.Map<String, Object>> steps = new ArrayList<>();
        List<String> tokens = new ArrayList<>();

        service.stream(new ChatRequest("你好", null, null, null, null), 7L,
                sources -> assertThat(sources).isEmpty(), tokens::add, steps::add);

        assertThat(tokens).containsExactly("你好！");
        assertThat(steps).extracting(step -> step.get("step"))
                .contains("started", "route_decided", "retrieval_plan", "document_profile_search_started",
                        "document_candidate_sources", "document_profiles", "route_selected", "generating",
                        "answer_generated", "conversation_saved");
        assertThat(steps.stream().filter(step -> "route_decided".equals(step.get("step"))).findFirst()
                .orElseThrow()).containsEntry("provisionalRoute", "GENERAL")
                .containsEntry("reason", "Greeting");
        assertThat(steps.stream().filter(step -> "retrieval_plan".equals(step.get("step"))).findFirst()
                .orElseThrow()).containsEntry("summarySearchEnabled", true)
                .containsEntry("reason", "UNCERTAIN_ROUTING_INTENT");
        assertThat(steps.stream().filter(step -> "route_selected".equals(step.get("step"))).findFirst()
                .orElseThrow()).containsEntry("route", "GENERAL").containsEntry("routingModelPurpose", "ROUTING")
                .containsKeys("requestId", "elapsedMs", "eventIntervalMs", "reason")
                .doesNotContainKey("durationMs");
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void evaluationEntryUsesTheProductionStreamAndAnExplicitUserConversation() {
        String question="Question under evaluation";
        String conversationId="df6a1786-54c1-4dd5-849e-5c362997a26e";
        ResolvedModel chatModel=new ResolvedModel(ModelPurpose.CHAT,ModelProvider.CLOUDFLARE,
                "chat-model","secret","account",null);
        ResolvedModel routingModel=new ResolvedModel(ModelPurpose.ROUTING,ModelProvider.CLOUDFLARE,
                "routing-model","secret","account",null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(chatModel));
        when(models.resolve(ModelPurpose.ROUTING)).thenReturn(Optional.of(routingModel));
        when(completion.route(routingModel,question,List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL,null,"Evaluation fixture",null));
        when(history.recent(7L,conversationId)).thenReturn(List.of());
        when(history.totalTurns(7L,conversationId)).thenReturn(0L);
        org.mockito.Mockito.doAnswer(invocation->{
            java.util.function.Consumer<String> token=invocation.getArgument(5);
            token.accept("Actual production answer");
            return null;
        }).when(completion).stream(eq(chatModel),eq(question),eq(""),eq(0.2),
                org.mockito.ArgumentMatchers.isNull(),any(),any());
        List<Map<String,Object>> events=new ArrayList<>();
        List<String> answer=new ArrayList<>();

        service.streamForEvaluation(new ChatRequest(question,null,5,null,null,null,conversationId,null,null),
                7L,EvidenceProcessingMode.DIRECT,sources->assertThat(sources).isEmpty(),answer::add,events::add,List.of());

        assertThat(answer).containsExactly("Actual production answer");
        assertThat(events.stream().filter(event->"evidence_mode".equals(event.get("step"))).findFirst().orElseThrow())
                .containsEntry("mode","DIRECT");
        verify(completion).route(routingModel,question,List.of());
        verify(history).append(eq(7L),eq(conversationId),org.mockito.ArgumentMatchers.matches("[0-9a-f-]{36}"),eq(question),eq("Actual production answer"),anyList());
    }

    @Test
    void synchronousAndStreamAnswersPreserveIdenticalNumericMarkdownAndCitationText() {
        String question = "Repeat the recorded values";
        String answer = "17 minutes; 12.5% on 2026-12-18 at 10:30 for $31 [1] [ordinary]\n1. item\n- next";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ChatRequest request = new ChatRequest(question, null, null, null, null, ChatMode.CHAT);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "General response", null, Map.of(), false,
                KnowledgeBaseSearchIntent.NOT_REQUIRED));
        when(completion.complete(eq(model), eq(question), eq(""), eq(0.2), isNull())).thenReturn(answer);
        org.mockito.Mockito.doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<String> onToken = invocation.getArgument(5);
            onToken.accept("17");
            onToken.accept(" minutes; 12");
            onToken.accept(".5% on 2026-12-18 at 10:30 for $31");
            onToken.accept(" [");
            onToken.accept("1");
            onToken.accept("] [ordinary]\n1. item\n- next");
            return null;
        }).when(completion).stream(eq(model), eq(question), eq(""), eq(0.2), isNull(), any(), any());

        ChatResponse synchronous = service.ask(request);
        List<String> tokens = new ArrayList<>();
        service.stream(request, ignored -> {}, tokens::add);

        assertThat(synchronous.answer()).isEqualTo(answer);
        assertThat(String.join("", tokens)).isEqualTo(synchronous.answer());
        assertThat(synchronous.sources()).isEmpty();
        verify(completion, times(1)).complete(eq(model), eq(question), eq(""), eq(0.2), isNull());
        verify(completion, times(1)).stream(eq(model), eq(question), eq(""), eq(0.2), isNull(), any(), any());
    }

    @Test
    void generalRouteStillRetrievesAndUsesRelevantOriginalChunkEvidence() {
        String question = "Summarize the configured service";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit passage = new ChunkSearchHit("doc-1", "ing-1", "service.txt", "TEXT", 2,
                "The service processes payment requests and retries failures.", 0, 60, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL, question,
                        "General information requested", null));
        DocumentProfileHit profile = new DocumentProfileHit("doc-1", "candidate.docx",
                "A potentially similar document summary", 1.3);
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(profile));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.complete(eq(model), eq(question), contains("payment requests"), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("The service processes payment requests.[1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);

        assertThat(response.answer()).contains("payment requests");
        assertThat(response.sources()).containsExactly(passage);
        verify(profileSearch).searchDocumentProfiles(question, 5);
        verify(search).answerSearchSession(question);
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        assertThat(trace.getValue().steps().stream().filter(step -> "route_selected".equals(step.get("step")))
                .findFirst().orElseThrow()).containsEntry("route", "DOCUMENT");
    }

    @Test
    void assistantIdentityAndGreetingSkipAllDocumentAndEvidenceChecks() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        for (String question : List.of("你是谁", "你好")) {
            org.mockito.Mockito.doReturn(new ChatRoutingDecision(ChatRoute.GENERAL, null,
                    "Ordinary conversation", null, java.util.Map.of(), false,
                    KnowledgeBaseSearchIntent.NOT_REQUIRED)).when(completion).route(eq(model), eq(question), eq(List.of()));
            when(completion.complete(model, question, "", 0.2, null)).thenReturn("正常回答");

            ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

            assertThat(response.answer()).isEqualTo("正常回答");
            assertThat(response.sources()).isEmpty();
        }
        verify(profileSearch, never()).searchDocumentProfiles(any(), org.mockito.ArgumentMatchers.anyInt());
        verify(profileSearch, never()).searchDocumentProfilesByMetadata(org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(profileSearch, never()).searchDocumentProfilesByMetadataTerms(org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(completion, never()).assessDocuments(any(), any(), any());
        verify(completion, never()).assessSources(any(), any(), any(), any());
        verify(completion, never()).requiresDocumentEvidence(any(), any(), any());
        verify(completion).complete(model, "你是谁", "", 0.2, null);
        verify(completion).complete(model, "你好", "", 0.2, null);
    }

    @Test
    void explicitDocumentFactStillRequiresEvidenceWhenRouterProposesGeneral() {
        String question = "你好，帮我查合同违约金";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, question, "Document fact request", null, java.util.Map.of(), false,
                KnowledgeBaseSearchIntent.REQUIRED));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("没有找到能够支持回答的内容");
        verify(profileSearch).searchDocumentProfiles(question, 5);
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
        verify(completion, never()).requiresDocumentEvidence(any(), any(), any());
    }

    @Test
    void metadataExactMatchCanSelectDocumentWhenSummaryDoesNotMatchAndChunksOmitEntityName() {
        String question = "What projects did Aurora Platform deliver?";
        String query = "Aurora Platform project experience";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit profile = new DocumentProfileHit("doc-meta", "ing-4", "portfolio.docx",
                "", "Entity: Aurora Platform (project)", "FAILED", "UNKNOWN", 0);
        ChunkSearchHit passage = new ChunkSearchHit("doc-meta", "ing-4", "portfolio.docx", "DOCX", 4,
                "Delivered an event processing platform using Java and Kafka.", 0, 60, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, query, "Initial route is general", null,
                java.util.Map.of("entity_names", "Aurora Platform"), true));
        when(profileSearch.searchDocumentProfiles(query, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadata(5, null,
                java.util.Map.of("entity_names", "Aurora Platform"))).thenReturn(List.of(profile));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.complete(eq(model), eq(question), contains("event processing platform"), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("Aurora Platform delivered an event processing platform.[1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);

        assertThat(response.sources()).containsExactly(passage);
        ArgumentCaptor<ChunkSearchRequest> searchRequest = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(searchRequest.capture());
        assertThat(searchRequest.getValue().documentId()).isEqualTo("doc-meta");
        assertThat(searchRequest.getValue().documentVersion()).isEqualTo("ing-4");
        verify(completion, never()).assessDocuments(any(), any(), any());
        verify(profileSearch).searchDocumentProfilesByMetadata(5, null,
                java.util.Map.of("entity_names", "Aurora Platform"));
    }

    @Test
    void requiredEntityFactsAreWithheldWhenNoChunkEvidenceSupportsThem() {
        String question = "Summarize the facts about Aurora Platform";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, question, "Specific entity facts need grounding", null,
                java.util.Map.of(), true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("cannot answer from them");
        assertThat(response.sources()).isEmpty();
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void searchesChunksBeforeDecidingHowToHandleMultipleExactMetadataMatches() {
        String question = "Summarize Atlas Portal";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "atlas-overview.docx",
                "", "Entity: Atlas Portal", "GENERATED", "FULL", 0);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "atlas-migration.docx",
                "", "Entity: Atlas Portal", "GENERATED", "FULL", 0);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, question, "Need exact entity evidence", null,
                java.util.Map.of("entity_names", "Atlas Portal"), true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadata(5, null,
                java.util.Map.of("entity_names", "Atlas Portal"))).thenReturn(List.of(first, second));

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("cannot answer from them");
        assertThat(response.sources()).isEmpty();
        ArgumentCaptor<ChunkSearchRequest> requests = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search, org.mockito.Mockito.times(4)).searchForAnswer(requests.capture());
        assertThat(requests.getAllValues()).extracting(ChunkSearchRequest::documentId)
                .containsOnly("doc-a", "doc-b");
        verify(completion, never()).assessSources(any(), any(), any(), any());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void generalKnowledgeQuestionStillGetsNormalAnswerWhenNoDocumentsMatch() {
        String question = "What is Spring Boot?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "General concept explanation", null));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(completion.complete(model, question, "", 0.2, null)).thenReturn("Spring Boot simplifies Spring applications.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("Spring Boot");
        assertThat(response.sources()).isEmpty();
        verify(profileSearch).searchDocumentProfiles(question, 5);
        verify(search, never()).answerSearchSession(any());
    }

    @Test
    void uncertainFallbackAfterRoutingFailureStillSearchesAndReturnsAnAnswer() {
        String question = "A named entity summary request";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.UNCERTAIN, question, "Routing decision unavailable; use original question.", null,
                java.util.Map.of(), false, KnowledgeBaseSearchIntent.UNCERTAIN));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("I cannot verify a specific identity from the available documents.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("cannot verify");
        assertThat(response.sources()).isEmpty();
        verify(profileSearch).searchDocumentProfiles(question, 5);
        verify(completion).complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void uncertainRouteUsesSummaryAsLocatorThenFinalizesFromChunkEvidence() {
        String question = "Summarize the configured candidate";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit passage = new ChunkSearchHit("doc", "ing-1", "candidate.docx", "DOCX", 0,
                "Relevant facts from the selected document", 0, 40, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.UNCERTAIN, question, "Intent needs evidence", null));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("Answer based on the selected document.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);

        assertThat(response.sources()).containsExactly(passage);
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        List<String> steps = trace.getValue().steps().stream()
                .map(step -> String.valueOf(step.get("step"))).toList();
        assertThat(steps.indexOf("evidence_assessed")).isLessThan(steps.indexOf("route_selected"));
        assertThat(trace.getValue().steps().stream().filter(step -> "route_selected".equals(step.get("step")))
                .findFirst().orElseThrow()).containsEntry("route", "DOCUMENT");
    }

    @Test
    void uncertainRouteRetriesEmptySummarySearchWithOriginalQuestion() {
        String question = "李二龙是谁？";
        String rewritten = "the person 李二龙 identity";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit profile = new DocumentProfileHit("resume", "resume.docx",
                "A resume describing the person and work history", 1.2);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.UNCERTAIN, rewritten, "Could be private information", null));
        when(profileSearch.searchDocumentProfiles(rewritten, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of(profile));
        when(completion.assessDocuments(model, rewritten, List.of(profile))).thenReturn(List.of(
                new ChatCompletionClient.DocumentJudgment(profile, true, "Potentially relevant")));
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("没有找到足够的简历内容。");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null), 7L);

        assertThat(response.sources()).isEmpty();
        verify(profileSearch).searchDocumentProfiles(rewritten, 5);
        verify(profileSearch).searchDocumentProfiles(question, 10);
        verify(completion).complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void partialEvidenceTriggersOneBoundedExpansionWithinSelectedDocument() {
        String question = "What work did the candidate do?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit first = new ChunkSearchHit("doc", "ing-1", "candidate.docx", "DOCX", 0,
                "Built backend services", 0, 22, List.of(), 0.9);
        ChunkSearchHit second = new ChunkSearchHit("doc", "ing-1", "candidate.docx", "DOCX", 1,
                "Led deployment and production support", 23, 60, List.of(), 0.8);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.DOCUMENT, question, "Document facts requested", null));
        org.mockito.Mockito.doAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return request.size() > 5 ? List.of(first, second) : List.of(first);
        }).when(answerSearch).search(any());
        when(completion.assessSources(eq(model), eq(question), any(), any()))
                .thenReturn(List.of(new ChatCompletionClient.SourceJudgment(first, true, "Partial fact",
                                EvidenceSufficiency.PARTIAL)),
                        List.of(new ChatCompletionClient.SourceJudgment(first, true, "Supported",
                                        EvidenceSufficiency.SUFFICIENT),
                                new ChatCompletionClient.SourceJudgment(second, true, "Supported",
                                        EvidenceSufficiency.SUFFICIENT)));
        when(completion.assessSources(eq(model), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class)))
                .thenReturn(List.of(new ChatCompletionClient.SourceJudgment(first, true, "Partial fact",
                                EvidenceSufficiency.PARTIAL,
                                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                                List.of("N1"), true, EvidenceSufficiency.PARTIAL)),
                        List.of(new ChatCompletionClient.SourceJudgment(first, true, "Supported",
                                        EvidenceSufficiency.SUFFICIENT,
                                        ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true,
                                        false, List.of("N1"), true, EvidenceSufficiency.SUFFICIENT),
                                new ChatCompletionClient.SourceJudgment(second, true, "Supported",
                                        EvidenceSufficiency.SUFFICIENT,
                                        ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true,
                                        false, List.of("N1"), true, EvidenceSufficiency.SUFFICIENT)));
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("The candidate built services and supported production.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(first, second);
        verify(answerSearch, org.mockito.Mockito.times(2)).search(any());
        verify(search).answerSearchSession(question);
        verify(completion, times(2)).assessSources(eq(model), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class));
    }

    @Test
    void narrowsExplicitDocumentTitleBeforeSearchingAndRecordsTrace() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, "请总结 handbook.pdf", List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.DOCUMENT, "handbook policy", "Named document",
                        "handbook.pdf"));
        when(documents.findByExactFileName("handbook.pdf", 2)).thenReturn(List.of(new DocumentSummary(
                "doc-1", "handbook.pdf", "PDF", "hash", 100, 1, "ing", "COMPLETED",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        when(search.searchForAnswer(any())).thenReturn(List.of());
        when(completion.complete(model, "请总结 handbook.pdf", "", 0.2, null))
                .thenReturn("没有找到相关内容。");

        service.ask(new ChatRequest("请总结 handbook.pdf", null, null, null, null), 7L);

        ArgumentCaptor<ChunkSearchRequest> request = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search, org.mockito.Mockito.times(2)).searchForAnswer(request.capture());
        assertThat(request.getAllValues()).allSatisfy(item -> {
            assertThat(item.documentId()).isEqualTo("doc-1");
            assertThat(item.query()).isEqualTo("handbook policy");
        });
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        assertThat(trace.getValue().status()).isEqualTo("COMPLETED");
        assertThat(trace.getValue().steps()).extracting(step -> step.get("step"))
                .contains("document_filter", "route_selected", "retrieved");
    }

    @Test
    void selectsDocumentsFromSummariesBeforeSearchingTheirChunks() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit resume = new DocumentProfileHit("resume", "ing-2", "resume.pdf",
                "李二龙 Java 开发简历和支付项目", "", "GENERATED", "FULL", 2.1);
        DocumentProfileHit handbook = new DocumentProfileHit("handbook", "handbook.pdf",
                "公司考勤制度", 1.2);
        ChunkSearchHit passage = new ChunkSearchHit("resume", "ing-2", "resume.pdf", "PDF", 0,
                "李二龙参与支付系统开发", 0, 12, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(profileSearch.searchDocumentProfiles("李二龙的项目", 5))
                .thenReturn(List.of(resume, handbook));
        when(completion.assessDocuments(model, "李二龙的项目", List.of(resume, handbook)))
                .thenReturn(List.of(new ChatCompletionClient.DocumentJudgment(resume, true, "Named subject"),
                        new ChatCompletionClient.DocumentJudgment(handbook, false, "Unrelated policy")));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.assessSources(eq(model), eq("李二龙的项目"), any(), any()))
                .thenReturn(List.of(accept(passage)));
        when(completion.complete(eq(model), eq("李二龙的项目"), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("李二龙参与支付系统开发。[1]");

        ChatResponse response = service.ask(new ChatRequest("李二龙的项目", null,
                null, null, null), 7L);

        assertThat(response.sources()).containsExactly(passage);
        ArgumentCaptor<ChunkSearchRequest> request = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(request.capture());
        assertThat(request.getValue().documentId()).isEqualTo("resume");
        assertThat(request.getValue().documentVersion()).isEqualTo("ing-2");
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        assertThat(trace.getValue().steps()).extracting(step -> step.get("step"))
                .contains("document_profiles", "document_selection", "evidence_selected");
    }

    @Test
    void savesFailedRouteForTroubleshooting() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, "Question", List.of()))
                .thenThrow(new ChatCompletionException("Routing model returned an invalid decision"));

        assertThatThrownBy(() -> service.ask(new ChatRequest("Question", null, null,
                null, null), 7L)).isInstanceOf(ChatCompletionException.class);

        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), eq(null), trace.capture());
        assertThat(trace.getValue().status()).isEqualTo("FAILED");
        assertThat(trace.getValue().error()).contains("invalid decision");
    }

    @Test
    void sendsSelectedConversationIdToHistoryForQuestionAndAnswer() {
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(completion.complete(model, "你好", "", 0.2, null)).thenReturn("你好！");

        service.ask(new ChatRequest("你好", null, null, null, null, ChatMode.CHAT, id), 7L);

        verify(history).recent(7L, id);
        verify(history).append(eq(7L),eq(id),org.mockito.ArgumentMatchers.matches("[0-9a-f-]{36}"),eq("你好"),eq("你好！"),eq(List.of()));
        verify(history, never()).recent(7L, null);
    }

    @Test
    void answersUsingRetrievedPassagesAndReturnsSources() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 0,
                "The rule is approval.", 0, 21, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(hit));
        when(completion.assessSources(eq(model), eq("What is the rule?"), any(), any()))
                .thenReturn(List.of(accept(hit)));
        when(completion.complete(eq(model), eq("What is the rule?"),
                contains("[1] [RELATION_VALIDATED; needIds=[N1]; needCoverage={N1=COMPLETE}"),
                eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("Approval is required. [1]");

        ChatResponse response = service.ask(new ChatRequest("What is the rule?", null, null, null, null));

        assertThat(response.answer()).isEqualTo("Approval is required. [1]");
        assertThat(response.sources()).containsExactly(hit);
        ArgumentCaptor<ChunkSearchRequest> searchRequest = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(searchRequest.capture());
        assertThat(searchRequest.getValue().documentId()).isEqualTo("doc");
    }

    @Test
    void structuredRoutingFactsReachReviewedNeedAndPreserveOriginalActionSemantics() {
        String question = "At Example Site, how many minutes are allowed to complete equipment repair?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 0,
                "The repair must be completed within 30 minutes.", 0, 48, List.of(), 0.9);
        ChatRoutingDecision.FactRequirement requirement = new ChatRoutingDecision.FactRequirement(
                List.of("equipment repair"), "equipment repair", "required duration", "current policy",
                true, "Example Site", "LOCATION", "complete equipment repair", "current policy", "minutes",
                "CURRENT_MESSAGE", "CURRENT_MESSAGE", "VALID", false, "");
        ChatRoutingDecision route = new ChatRoutingDecision(ChatRoute.DOCUMENT, "repair duration",
                "Document fact requested", null, Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of("required duration"), List.of(requirement), true);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        org.mockito.Mockito.doReturn(route).when(completion).route(any(), eq(question), anyList());
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(hit));
        when(completion.assessSources(any(), any(), any(), any(), anyBoolean(), any(EvidenceObligations.class),
                anySet(), any())).thenAnswer(invocation -> {
                    EvidenceObligations.Need need = ((EvidenceObligations) invocation.getArgument(5)).needs().get(0);
                    return List.of(new ChatCompletionClient.SourceJudgment(hit, true, "Supported", 
                            EvidenceSufficiency.SUFFICIENT,
                            ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                            List.of(need.id()), true, EvidenceSufficiency.SUFFICIENT, List.of(), List.of(),
                            Map.of(need.id(), "COMPLETE")));
                });
        when(completion.complete(eq(model), eq(question), any(), anyDouble(), isNull()))
                .thenReturn("The duration is 30 minutes. [1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(hit);
        ArgumentCaptor<EvidenceObligations> obligations = ArgumentCaptor.forClass(EvidenceObligations.class);
        verify(completion).assessSources(eq(model), any(), anyList(), anyMap(), anyBoolean(),
                obligations.capture(), anySet(), any());
        assertThat(obligations.getValue().needs()).singleElement().satisfies(need -> {
            assertThat(need.subject()).isEqualTo("Example Site");
            assertThat(need.object()).isEqualTo("equipment repair");
            assertThat(need.fact()).isEqualTo("required duration");
            assertThat(need.action()).isEqualTo("complete equipment repair");
            assertThat(need.timeScope()).isEqualTo("current policy");
            assertThat(need.unit()).isEqualTo("minutes");
            assertThat(need.completenessRequired()).isFalse();
        });
    }

    @Test
    void doesNotReauditAnUncoveredNeedAgainstTheSameCandidateWindow() {
        ReflectionTestUtils.setField(service, "retrievalExpansionEnabled", false);
        String question = "For the service, what is the duration and what is the fee?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "ing", "record.txt", "TEXT", 0,
                "The duration is 20 minutes. The fee is not stated.", 0, 52, List.of(), 0.9);
        ChatRoutingDecision.FactRequirement duration = new ChatRoutingDecision.FactRequirement(
                List.of("service"), "service", "duration", "", true, "Example Site", "LOCATION",
                "use the service", "", "minutes", "CURRENT_MESSAGE", "CURRENT_MESSAGE", "VALID", false, "");
        ChatRoutingDecision.FactRequirement fee = new ChatRoutingDecision.FactRequirement(
                List.of("service"), "service", "fee", "", true, "Example Site", "LOCATION",
                "use the service", "", "credits", "CURRENT_MESSAGE", "CURRENT_MESSAGE", "VALID", false, "");
        ChatRoutingDecision route = new ChatRoutingDecision(ChatRoute.DOCUMENT, "service duration and fee",
                "Document facts requested", null, Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of(), List.of(duration, fee), true);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        org.mockito.Mockito.doReturn(route).when(completion).route(any(), eq(question), anyList());
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(hit));
        when(completion.assessSources(any(), any(), any(), anyMap(), anyBoolean(), any(EvidenceObligations.class),
                anySet(), any())).thenReturn(List.of(new ChatCompletionClient.SourceJudgment(hit, true,
                        "One requested fact is supported", EvidenceSufficiency.PARTIAL,
                        ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                        List.of("N1"), true, EvidenceSufficiency.PARTIAL, List.of(), List.of(),
                        Map.of("N1", "COMPLETE", "N2", "UNSUPPORTED"))));
        when(completion.complete(eq(model), eq(question), any(), anyDouble(), isNull()))
                .thenReturn("The duration is 20 minutes; the fee is not confirmed. [1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(hit);
        verify(completion, times(1)).assessSources(any(), any(), anyList(), anyMap(), anyBoolean(),
                any(EvidenceObligations.class), anySet(), any());
    }

    @Test
    void recoveryUnknownCoverageCannotUpgradePreviouslyUnsupportedNeedToComplete() {
        List<ChatRoutingDecision.FactRequirement> requirements = List.of(
                new ChatRoutingDecision.FactRequirement(List.of("service"), "service", "duration", "", true),
                new ChatRoutingDecision.FactRequirement(List.of("service"), "service", "fee", "", true));
        EvidenceObligations obligations = EvidenceObligations.build("For service, give duration and fee.",
                "For service, give duration and fee.", List.of(), List.of(), requirements, true);
        ChunkSearchHit first = new ChunkSearchHit("doc-a", "ing-a", "first.txt", "TEXT", 0,
                "The duration is 20 minutes.", 0, 28, List.of(), 0.9);
        ChunkSearchHit added = new ChunkSearchHit("doc-b", "ing-b", "added.txt", "TEXT", 1,
                "The related service is described.", 0, 34, List.of(), 0.8);
        EvidenceRelationJudgment durationRelation = new EvidenceRelationJudgment("N1", 1, "SUPPORTED",
                "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT", "ACCEPTED",
                "VALID_RELATION");
        EvidenceRelationJudgment feeRelation = new EvidenceRelationJudgment("N2", 1, "SUPPORTED",
                "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT", "ACCEPTED",
                "VALID_RELATION");
        var firstReview = new ChatCompletionClient.SourceJudgment(first, true, "Duration supported",
                EvidenceSufficiency.PARTIAL, ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(),
                true, false, List.of("N1"), true, EvidenceSufficiency.PARTIAL, List.of(),
                List.of(durationRelation), Map.of("N1", "COMPLETE", "N2", "UNSUPPORTED"));
        var recoveryReview = new ChatCompletionClient.SourceJudgment(added, true, "Fee relation uncertain",
                EvidenceSufficiency.PARTIAL, ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(),
                true, true, List.of("N2"), true, EvidenceSufficiency.PARTIAL, List.of(),
                List.of(feeRelation), Map.of("N2", "UNKNOWN"));

        @SuppressWarnings("unchecked")
        List<ChatCompletionClient.SourceJudgment> merged = org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service, "mergeEvidenceJudgments", List.of(first, added), List.of(firstReview),
                        List.of(added), List.of(recoveryReview), obligations, true);
        EvidenceCoverageDecision.Decision decision = EvidenceCoverageDecision.calculate(obligations, merged);

        assertThat(merged).extracting(ChatCompletionClient.SourceJudgment::needCoverage)
                .allSatisfy(coverage -> assertThat(coverage.get("N2")).isEqualTo("UNKNOWN"));
        assertThat(decision.supportedNeedIds()).containsExactly("N1", "N2");
        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.uncoveredNeedIds()).containsExactly("N2");
    }

    @Test
    void finalAnswerReceivesEvidenceBeyondTheFormerPrefixLimit() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        String content = "x".repeat(1_700) + " ABC12 has interval 69.";
        ChunkSearchHit hit = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 0,
                content, 0, content.length(), List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(hit));
        when(completion.assessSources(any(), any(), any(), any(), anyBoolean()))
                .thenReturn(List.of(accept(hit)));
        when(completion.complete(eq(model), eq("What is the interval for ABC12?"),
                contains("ABC12 has interval 69"),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("The interval is 69. [1]");

        ChatResponse response = service.ask(new ChatRequest(
                "What is the interval for ABC12?", null, null, null, null));

        assertThat(response.answer()).isEqualTo("The interval is 69. [1]");
        assertThat(response.sources()).containsExactly(hit);
    }

    @Test
    void directModeSendsAllTopRankedTargetPassagesWithoutCallingEvidenceReview() {
        String question = "Compare LXQ8102, LXQ8104, and LXQ8105 intervals from shortest to longest.";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        List<ChunkSearchHit> passages = List.of(
                new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 1,
                        "LXQ8102 has a verification interval of 29 minutes.", 0, 49, List.of(), 0.99),
                new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 2,
                        "LXQ8104 has a verification interval of 45 minutes.", 50, 99, List.of(), 0.98),
                new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 3,
                        "LXQ8105 has a verification interval of 53 minutes.", 100, 149, List.of(), 0.97));
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(passages);
        when(completion.completeDirect(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull())).thenReturn("Sorted intervals. [1][2][3]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactlyElementsOf(passages);
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        verify(completion).completeDirect(eq(model), eq(question), context.capture(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull());
        assertThat(context.getValue()).contains(
                "Requested mode: AUTO", "Resolved source route: DOCUMENT", "Document evidence required: true",
                "NORMAL means the candidate passed retrieval rules and the normal threshold only",
                "Candidate [1]", "Status: NORMAL - passed retrieval rules and threshold only; unreviewed",
                "<<<BEGIN CANDIDATE DATA>>>\nFile name: notes.txt\nOriginal passage:\n"
                        + passages.get(0).content() + "\n<<<END CANDIDATE DATA>>>",
                "Candidate [2]", "Candidate [3]", "NOT_INDEPENDENTLY_REVIEWED");
        verify(completion, never()).assessSources(any(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyMap());
        verify(models, never()).resolveDetailed(ModelPurpose.EVIDENCE_REVIEW);
    }

    @Test
    void directModePassesNormalButUnreviewedBusinessCandidateWithStrictDocumentPolicy() {
        String question = "What is the replacement charge for the Northwind access pass?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit unrelated = new ChunkSearchHit("doc", "ing", "service-record.txt", "TEXT", 0,
                "A separate service charges 12 credits for a replacement item.", 0, 60, List.of(), 0.91);
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(unrelated));
        when(completion.completeDirect(eq(model), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The available passages cannot confirm the requested charge.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(unrelated);
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        verify(completion).completeDirect(eq(model), eq(question), context.capture(), eq(0.2), isNull());
        assertThat(context.getValue()).contains(
                "Document evidence required: true",
                "Candidate [1]",
                "NORMAL - passed retrieval rules and threshold only; unreviewed",
                "A separate service charges 12 credits for a replacement item.",
                "Use each source only within its stated authority.");
        assertThat(context.getValue()).doesNotContain("0.91");
        verify(completion, never()).assessSources(any(), any(), anyList(), any());
        verify(completion, times(1)).completeDirect(eq(model), eq(question), any(), eq(0.2), isNull());
    }

    @Test
    void directModeRecoversBoundedLowScoreVectorsOnlyWhenNormalCandidatesAreEmpty() {
        String question = "How long does the requested access code remain valid?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        List<ChunkSearchHit> fallbackHits = List.of(
                new ChunkSearchHit("doc-a", "v1", "a.txt", "TEXT", 0,
                        "A different location uses a 12 hour code.", 0, 39, List.of(), 0.773),
                new ChunkSearchHit("doc-b", "v4", "b.txt", "TEXT", 2,
                        "The requested access code remains valid for 24 hours.", 0, 54, List.of(), 0.7706),
                new ChunkSearchHit("doc-c", "v2", "c.txt", "TEXT", 1,
                        "A second relevant passage describes the replacement code.", 0, 58, List.of(), 0.7705));
        List<ChunkSearchService.VectorFallbackCandidate> fallbackCandidates = List.of(
                new ChunkSearchService.VectorFallbackCandidate(fallbackHits.get(0), 0.773, 1,
                        java.util.Map.of("scoped_vector", 1), true, null),
                new ChunkSearchService.VectorFallbackCandidate(fallbackHits.get(1), 0.7706, 2,
                        java.util.Map.of("scoped_vector", 2), true, null),
                new ChunkSearchService.VectorFallbackCandidate(fallbackHits.get(2), 0.7705, 3,
                        java.util.Map.of("scoped_vector", 3), true, null));
        VectorRetrievalSettings settings = new VectorRetrievalSettings(0.8, true, 0.75, 3);
        when(search.vectorSettings()).thenReturn(settings);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of());
        when(answerSearch.embeddingConfigured()).thenReturn(true);
        when(answerSearch.embeddingStatus()).thenReturn("SUCCESS");
        when(answerSearch.metrics()).thenReturn(List.of(
                new ChunkSearchService.ChannelMetric("scoped_keyword", "doc", null, "COMPLETED",
                        0, 0, 2, 1, 5, 0L, "Eq", null, null, null, java.util.Map.of(), 1),
                new ChunkSearchService.ChannelMetric("scoped_vector", "doc", null, "COMPLETED",
                        3, 3, 3, 1, 5, 3L, "Eq", 5, 100, null, java.util.Map.of(), 1)));
        when(answerSearch.vectorFallbackCandidates(anyList(), eq(false), eq(3))).thenReturn(
                new ChunkSearchService.VectorFallbackResult(3, 3, 3, 0, 0,
                        fallbackCandidates, fallbackCandidates));
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        List<java.util.Map<String, Object>> events = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> context = new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            context.set(invocation.getArgument(2));
            invocation.<java.util.function.Consumer<String>>getArgument(5).accept("The valid period is 24 hours. [2]");
            return null;
        }).when(completion).streamDirect(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull(), any(), any());

        service.stream(new ChatRequest(question, null, null, null, null), null,
                ignored -> {}, ignored -> {}, events::add);

        assertThat(context.get()).contains("Candidate [1]",
                "Status: VECTOR_FALLBACK - low-score recovery candidate; unreviewed",
                fallbackHits.get(0).content(), fallbackHits.get(1).content(), fallbackHits.get(2).content(),
                "Retrieval rank and vector score do not establish relevance.");
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "vector_fallback").containsEntry("enabled", true)
                .containsEntry("triggered", true).containsEntry("reason", "RECOVERED")
                .containsEntry("normalCandidateCount", 0).containsEntry("recoveredCandidateCount", 3));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "answer_context_sources").containsEntry("sourceCount", 3));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "answer_citation_mapping")
                .satisfies(value -> assertThat(value.get("citedSources").toString())
                        .contains("VECTOR_FALLBACK")));
        verify(completion, never()).assessSources(any(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyMap());
        verify(search, times(1)).searchForAnswer(any(ChunkSearchRequest.class));
    }

    @Test
    void directModeTraceReportsModeFingerprintAndSources() {
        String question = "Compare LXQ8102 and LXQ8104.";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit first = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 1,
                "LXQ8102 interval is 29 minutes.", 0, 31, List.of(), 0.99);
        ChunkSearchHit second = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 2,
                "LXQ8104 interval is 45 minutes.", 32, 63, List.of(), 0.98);
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        when(search.vectorSettings()).thenReturn(new VectorRetrievalSettings(0.8, true, 0.75, 3));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(first, second));
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.<java.util.function.Consumer<String>>getArgument(5).accept("Answer [1][2]");
            return null;
        }).when(completion).streamDirect(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull(), any(), any());
        List<java.util.Map<String, Object>> events = new ArrayList<>();

        service.stream(new ChatRequest(question, null, null, null, null), null,
                ignored -> {}, ignored -> {}, events::add);

        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "evidence_mode").containsEntry("mode", "DIRECT"));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "evidence_candidate_snapshot")
                .containsEntry("candidateCount", 2)
                .containsKey("fingerprint"));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "evidence_assessment_skipped")
                .containsEntry("evidenceModelCalls", 0));
        assertThat(events).noneSatisfy(event -> assertThat(event).containsEntry("step", "retrieval_expansion"));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "answer_context_sources")
                .containsEntry("sourceCount", 2));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "vector_fallback")
                .containsEntry("triggered", false)
                .containsEntry("reason", "NORMAL_CANDIDATES_PRESENT")
                .containsEntry("normalCandidateCount", 2));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "model_call_plan")
                .containsEntry("finalAnswerModelCalls", 1));
        assertThat(events).anySatisfy(event -> assertThat(event)
                .containsEntry("step", "answer_citation_mapping")
                .containsEntry("providedSourceCount", 2).containsEntry("citedSourceCount", 2)
                .containsEntry("providedReferences", List.of("doc:ing:1", "doc:ing:2")));
    }

    @Test
    void directModeRejectsOnlyExplicitMetadataSubjectConflictAndKeepsUnlabeledPassage() {
        String question = "What is the Northwind interval?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit conflicting = new ChunkSearchHit("other", "ing-other", "other.txt", "TEXT", 1,
                "Southridge interval is 12 minutes.", 0, 34, List.of(), 0.99);
        ChunkSearchHit unlabeled = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 2,
                "The interval is 18 minutes.", 35, 63, List.of(), 0.98);
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(
                new DocumentProfileHit("doc", "notes.txt", "Northwind notes", "Subject: Northwind", 1.0),
                new DocumentProfileHit("other", "other.txt", "Southridge notes", "Subject: Southridge", 0.9)));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation ->
                "other".equals(((ChunkSearchRequest) invocation.getArgument(0)).documentId())
                        ? List.of(conflicting) : List.of(unlabeled));
        when(completion.completeDirect(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull())).thenReturn("The passage does not identify the subject.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(unlabeled);
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        verify(completion).completeDirect(eq(model), eq(question), context.capture(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull());
        assertThat(context.getValue()).contains(unlabeled.content()).doesNotContain(conflicting.content());
    }

    @Test
    void reviewedAndDirectModesUseTheSameFixedCandidateSnapshot() {
        String question = "Summarize these notes.";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit first = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 1,
                "The first interval is 29 minutes.", 0, 31, List.of(), 0.99);
        ChunkSearchHit second = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 2,
                "The second interval is 45 minutes.", 32, 63, List.of(), 0.98);
        List<ChunkSearchHit> fixedCandidates = List.of(first, second);
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        ReflectionTestUtils.setField(service, "retrievalExpansionEnabled", false);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(fixedCandidates);
        when(completion.assessSources(any(), any(), anyList(), org.mockito.ArgumentMatchers.anyMap(), anyBoolean(),
                any(EvidenceObligations.class))).thenReturn(List.of());
        org.mockito.Mockito.clearInvocations(completion);

        SearchTestResult direct = service.testSearch(new SearchTestRequest(
                question, null, null, null, 5, true));
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "REVIEWED");
        SearchTestResult reviewed = service.testSearch(new SearchTestRequest(
                question, null, null, null, 5, true));

        assertThat(direct.candidates()).containsExactlyElementsOf(fixedCandidates);
        assertThat(reviewed.candidates()).containsExactlyElementsOf(fixedCandidates);
        assertThat(direct.sources()).containsExactlyElementsOf(fixedCandidates);
        assertThat(reviewed.sources()).isEmpty();
        assertThat(direct.stages()).filteredOn(stage -> "evidence_candidate_snapshot".equals(stage.get("step")))
                .extracting(stage -> stage.get("fingerprint"))
                .containsExactly(reviewed.stages().stream()
                        .filter(stage -> "evidence_candidate_snapshot".equals(stage.get("step")))
                        .findFirst().orElseThrow().get("fingerprint"));
        verify(completion, times(1)).assessSources(any(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyMap(), anyBoolean(), any(EvidenceObligations.class));
    }

    @Test
    void reviewedCandidatesAndLowScoreSupplementalAreSentTogetherForOneAssessment() {
        String question = "What does the record say about the access process?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit normal = new ChunkSearchHit("doc", "ing-current", "record.txt", "TEXT", 0,
                "The access process is recorded.", 0, 31, List.of(), 0.84);
        ChunkSearchHit supplemental = new ChunkSearchHit("doc", "ing-current", "record.txt", "TEXT", 1,
                "The access code process is described.", 32, 68, List.of(), 0.77);
        EmbeddingService embedding = mock(EmbeddingService.class);
        EmbeddingService.SearchSession embeddingSession = mock(EmbeddingService.SearchSession.class);
        ElasticsearchChunkSearch chunkIndex = mock(ElasticsearchChunkSearch.class);
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        when(scopes.resolve(null, null, null)).thenReturn(List.of("doc"));
        when(documents.findDocument("doc")).thenReturn(Optional.of(new DocumentSummary("doc", "record.txt",
                "TEXT", "hash", 68, 2, "ing-current", "READY", null, null)));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Document evidence requested", null));
        when(profileSearch.searchDocumentProfiles(any(), anyInt(), any(), any(), anyList())).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(anyInt(), any(), any(), anyList()))
                .thenReturn(List.of());
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("provider:model");
        when(embeddingSession.embed(question)).thenReturn(List.of(0.1f));
        when(chunkIndex.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(), request.page(), request.size(), 0);
        });
        when(chunkIndex.searchByVector(any(ChunkSearchRequest.class), any(), any())).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(normal, supplemental), request.page(), request.size(), 2);
        });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The available record describes the access process.");
        ChunkSearchService configuredSearch = new ChunkSearchService(chunkIndex, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, false, 0.75, 3, true, 0.75, 3));
        ChatService configuredService = new ChatService(configuredSearch, models, completion, history,
                documents, traces, profileSearch, MetadataFieldRegistry.defaults(),
                RagSearchExecutors.directForTests(), scopes);
        ReflectionTestUtils.setField(configuredService, "retrievalExpansionEnabled", false);

        ChatResponse response = configuredService.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(normal, supplemental);
        ArgumentCaptor<List<ChunkSearchHit>> candidates = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<java.util.Set<String>> supplementalReferences = ArgumentCaptor.forClass(java.util.Set.class);
        verify(completion, times(1)).assessSources(eq(model), eq(question), candidates.capture(), anyMap(),
                anyBoolean(), any(EvidenceObligations.class), supplementalReferences.capture());
        assertThat(candidates.getValue()).containsExactly(normal, supplemental);
        assertThat(supplementalReferences.getValue()).containsExactly("doc:ing-current:1");
        ArgumentCaptor<String> answerContext = ArgumentCaptor.forClass(String.class);
        verify(completion).complete(eq(model), eq(question), answerContext.capture(), eq(0.2), isNull());
        assertThat(answerContext.getValue()).contains("REVIEW_SUPPLEMENTAL").contains(supplemental.content());
        verify(embeddingSession, times(1)).embed(question);
    }

    @Test
    void invalidEvidenceModeFailsBeforeStartingTheChatFlow() {
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "AUTOMATIC");

        assertThatThrownBy(() -> service.ask(new ChatRequest("Question", null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rag.evidence.mode");
        verify(models, never()).resolve(any());
    }

    @Test
    void candidateFingerprintIsStableAndSensitiveToOrderAndVersion() {
        ChunkSearchHit first = new ChunkSearchHit("doc-a", "version-1", "a.txt", "TEXT", 0,
                "One.", 0, 4, List.of(), 0.9);
        ChunkSearchHit second = new ChunkSearchHit("doc-b", "version-2", "b.txt", "TEXT", 1,
                "Two.", 0, 4, List.of(), 0.8);
        String original = ReflectionTestUtils.invokeMethod(service, "candidateFingerprint", List.of(first, second));
        String repeated = ReflectionTestUtils.invokeMethod(service, "candidateFingerprint", List.of(first, second));
        String reordered = ReflectionTestUtils.invokeMethod(service, "candidateFingerprint", List.of(second, first));
        ChunkSearchHit changedVersion = new ChunkSearchHit("doc-a", "version-3", "a.txt", "TEXT", 0,
                "One.", 0, 4, List.of(), 0.9);
        String changed = ReflectionTestUtils.invokeMethod(service, "candidateFingerprint",
                List.of(changedVersion, second));

        assertThat(original).isEqualTo(repeated).isNotEqualTo(reordered).isNotEqualTo(changed);
    }

    @Test
    void requiresAnEnabledChatOrAnswerModel() {
        assertThatThrownBy(() -> service.ask(new ChatRequest("Question", null, null, null, null)))
                .isInstanceOf(ModelConfigurationUnavailableException.class);
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void fallsBackToGeneralAnswerWithoutSources() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, "介绍一下Java", List.of())).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL, null, "General technical concept", null));
        when(profileSearch.searchDocumentProfiles("介绍一下Java", 5)).thenReturn(List.of());
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of());
        when(completion.complete(model, "介绍一下Java", "", 0.2, null)).thenReturn("Java是一门编程语言。");

        ChatResponse response = service.ask(new ChatRequest("介绍一下Java", null, null, null, null, ChatMode.GENERAL));

        assertThat(response.answer()).isEqualTo("Java是一门编程语言。");
        assertThat(response.sources()).isEmpty();
        verify(profileSearch).searchDocumentProfiles("介绍一下Java", 5);
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void greetingWithoutRelevantHitsUsesOrdinaryChat() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of());
        when(completion.complete(model, "你好", "", 0.2, null)).thenReturn("你好！");

        ChatResponse response = service.ask(new ChatRequest("你好", null, null, null, null, ChatMode.CHAT));

        assertThat(response.answer()).isEqualTo("你好！");
        assertThat(response.sources()).isEmpty();
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void identityQuestionWithoutRelevantHitsUsesOrdinaryChatInSyncAndStream() {
        ChatRequest request = new ChatRequest("你好你是谁？", null, null, null, null, ChatMode.CHAT);
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of());
        when(completion.complete(model, request.question(), "", 0.2, null)).thenReturn("我是 AI 助手。");
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<String> onToken = invocation.getArgument(5);
            onToken.accept("我是 AI 助手。");
            return null;
        }).when(completion).stream(eq(model), eq(request.question()), eq(""), eq(0.2), org.mockito.ArgumentMatchers.isNull(), any(), any());

        ChatResponse response = service.ask(request);
        List<List<ChunkSearchHit>> sourceEvents = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        service.stream(request, sourceEvents::add, tokens::add);

        assertThat(response.answer()).isEqualTo("我是 AI 助手。");
        assertThat(response.answer()).doesNotContain("李二龙");
        assertThat(response.sources()).isEmpty();
        assertThat(sourceEvents).containsExactly(List.of());
        assertThat(tokens).containsExactly(response.answer());
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void resumeQuestionWithoutEvidenceDoesNotPassUnrelatedSources() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of());
        when(completion.complete(model, "总结李二龙的简历", "", 0.2, null))
                .thenReturn("我没有这份简历的资料，无法总结。");

        ChatResponse response = service.ask(new ChatRequest("总结李二龙的简历", null, null, null, null,
                ChatMode.DOCUMENT));

        assertThat(response.answer()).contains("没有找到能够支持回答");
        assertThat(response.sources()).isEmpty();
        verify(completion, never()).complete(eq(model), eq("总结李二龙的简历"), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void usesChatModelForOrdinaryConversationWithoutSearching() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(completion.complete(model, "谈谈Java", "", 0.2, null)).thenReturn("Java是一门编程语言。");

        ChatResponse response = service.ask(new ChatRequest("谈谈Java", null, null, null, null, ChatMode.CHAT));

        assertThat(response.answer()).isEqualTo("Java是一门编程语言。");
        assertThat(response.sources()).isEmpty();
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void generalRouteWithEmptyRouteMetadataUsesRawQuestionForIndependentExactMetadataRecall() {
        String question = "李二龙是谁？给我总结一下";
        String rewritten = "这个人的身份与经历";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit profile = new DocumentProfileHit("resume-doc", "ing-1", "resume.docx",
                "", "Entity: 李二龙 (resume subject)", "GENERATED", "FULL", 0);
        ChunkSearchHit first = new ChunkSearchHit("resume-doc", "ing-1", "resume.docx", "DOCX", 1,
                "具有十年以上后端开发经验，负责多个系统的设计与交付。", 0, 50, List.of(), 0.9);
        ChunkSearchHit second = new ChunkSearchHit("resume-doc", "ing-1", "resume.docx", "DOCX", 4,
                "参与多个 Java、Go 与 Web3 项目，承担后端架构和核心服务开发。", 51, 100, List.of(), 0.8);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, rewritten, "General route", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(rewritten, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5),
                org.mockito.ArgumentMatchers.isNull(), any())).thenAnswer(invocation -> {
                    java.util.Map<String, List<String>> terms = invocation.getArgument(2);
                    assertThat(terms.getOrDefault("entity_names", List.of())).contains("李二龙");
                    return List.of(profile);
                });
        when(completion.assessDocuments(model, rewritten, List.of(profile))).thenReturn(List.of(
                new ChatCompletionClient.DocumentJudgment(profile, true, "Exact Metadata candidate")));
        when(search.searchForAnswer(any())).thenAnswer(invocation -> {
            ChunkSearchRequest query = invocation.getArgument(0);
            assertThat(query.documentId()).isEqualTo("resume-doc");
            assertThat(query.documentVersion()).isEqualTo("ing-1");
            assertThat(query.metadataFilters()).isEmpty();
            return List.of(first, second);
        });
        when(completion.assessSources(eq(model), any(), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return List.of(new ChatCompletionClient.SourceJudgment(hits.get(0), true,
                    "Supported by source passages", EvidenceSufficiency.SUFFICIENT),
                    new ChatCompletionClient.SourceJudgment(hits.get(1), true,
                            "Supported by source passages", EvidenceSufficiency.SUFFICIENT));
        });
        when(completion.complete(eq(model), eq(question), contains("十年以上后端开发经验"), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("李二龙具有十年以上后端经验，参与 Java、Go 和 Web3 项目。[1][2]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("十年以上后端经验");
        assertThat(response.sources()).containsExactly(first, second);
        verify(completion, never()).requiresDocumentEvidence(any(), any(), any());
    }

    @Test
    void metadataCandidateWithoutRelevantChunksDoesNotCallFreeAnswerModel() {
        String question = "李二龙是谁？给我总结一下";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        DocumentProfileHit profile = new DocumentProfileHit("resume-doc", "ing-1", "resume.docx",
                "", "Entity: 李二龙", "GENERATED", "FULL", 0);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "General", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of(profile));
        when(completion.assessDocuments(model, question, List.of(profile))).thenReturn(List.of(
                new ChatCompletionClient.DocumentJudgment(profile, true, "Entity metadata match")));
        when(search.searchForAnswer(any())).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(10),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of(profile));
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.REQUIRED);

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("没有找到能够支持回答");
        verify(completion).requiresDocumentEvidence(model, question, List.of());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void sourceFreeGeneralKnowledgeCanProceedWhenFinalEvidencePolicyAllowsIt() {
        String question = "What is Spring Boot?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "General knowledge", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.NOT_REQUIRED);
        when(completion.complete(eq(model), eq(question), eq(""), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("Spring Boot helps build standalone Spring applications.");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("Spring Boot");
        verify(completion).complete(eq(model), eq(question), eq(""), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void ordinaryGreetingCanProceedAfterEmptyAutomaticKnowledgeBaseSearch() {
        String question = "你好";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "Greeting", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.NOT_REQUIRED);
        when(completion.complete(model, question, "", 0.2, null)).thenReturn("你好！有什么可以帮你？");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).isEqualTo("你好！有什么可以帮你？");
        assertThat(response.sources()).isEmpty();
        verify(completion).requiresDocumentEvidence(model, question, List.of());
        verify(completion).complete(model, question, "", 0.2, null);
    }

    @Test
    void selfIntroductionDoesNotRequireKnowledgeBaseEvidence() {
        String question = "介绍一下你自己";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "Conversational request", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.NOT_REQUIRED);
        when(completion.complete(model, question, "", 0.2, null)).thenReturn("我是一个 AI 助手。");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).isEqualTo("我是一个 AI 助手。");
        verify(completion).complete(model, question, "", 0.2, null);
    }

    @Test
    void conversationalPrefixDoesNotOverrideDocumentFactEvidenceRequirement() {
        String question = "你好，帮我查一下已上传合同的违约金";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "Misclassified as general", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.REQUIRED);

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("没有找到能够支持回答");
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void unavailableEvidencePolicyFallsBackToStructuredRouteWithoutCallingItMissingEvidence() {
        String question = "你好";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "Greeting", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.UNAVAILABLE);
        when(completion.complete(model, question, "", 0.2, null)).thenReturn("你好！");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).isEqualTo("你好！").doesNotContain("没有找到");
        verify(completion).complete(model, question, "", 0.2, null);
    }

    @Test
    void sourceFreeEntityQuestionWithGeneralFalseRouteIsWithheldBeforeAnswerModelInSyncAndStream() {
        String question = "李二龙是谁？给我总结一下";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "Misclassified as general", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5),
                org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(List.of());
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(completion.requiresDocumentEvidence(model, question, List.of()))
                .thenReturn(ChatCompletionClient.EvidencePolicyDecision.REQUIRED);

        ChatResponse syncResponse = service.ask(new ChatRequest(question, null, null, null, null));
        List<String> streamed = new ArrayList<>();
        service.stream(new ChatRequest(question, null, null, null, null), ignored -> {}, streamed::add);

        assertThat(syncResponse.answer()).contains("没有找到能够支持回答");
        assertThat(String.join("", streamed)).contains("没有找到能够支持回答");
        verify(completion, org.mockito.Mockito.times(2))
                .requiresDocumentEvidence(model, question, List.of());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
        verify(completion, never()).stream(any(), any(), any(), any(double.class), any(), any());
    }

    @Test
    void candidateSearchFailureIsReportedAsRetrievalFailureAndDoesNotFallThroughToAnswerModel() {
        String question = "李二龙是谁？给我总结一下";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.GENERAL, null, "General", null, java.util.Map.of(), false));
        when(profileSearch.searchDocumentProfiles(question, 5))
                .thenThrow(new com.example.raglab.infrastructure.elasticsearch.ChunkSearchException(
                        "ES unavailable", new IllegalStateException("connection failed")));
        when(profileSearch.searchDocumentProfiles(question, 10)).thenReturn(List.of());
        when(profileSearch.searchDocumentProfilesByMetadataTerms(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.nullable(String.class), any())).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("检索遇到问题");
        assertThat(response.sources()).isEmpty();
        verify(completion, never()).requiresDocumentEvidence(any(), any(), any());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void fallsBackToAnswerModelForOrdinaryConversation() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.complete(model, "谈谈Java", "", 0.2, null)).thenReturn("Java是一门编程语言。");

        ChatResponse response = service.ask(new ChatRequest("谈谈Java", null, null, null, null, ChatMode.CHAT));

        assertThat(response.answer()).isEqualTo("Java是一门编程语言。");
        assertThat(response.sources()).isEmpty();
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void fallsBackToChatModelForDocumentAnswers() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "ing", "notes.txt", "TEXT", 0,
                "The rule is approval.", 0, 21, List.of(), 0.9);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(hit));
        when(completion.assessSources(eq(model), eq("What is the rule?"), any(), any()))
                .thenReturn(List.of(accept(hit)));
        when(completion.complete(eq(model), eq("What is the rule?"),
                contains("[1] [RELATION_VALIDATED; needIds=[N1]; needCoverage={N1=COMPLETE}"),
                eq(0.2), org.mockito.ArgumentMatchers.isNull())).thenReturn("Approval. [1]");

        ChatResponse response = service.ask(new ChatRequest("What is the rule?", "doc", null, null, null));

        assertThat(response.answer()).isEqualTo("Approval. [1]");
        assertThat(response.sources()).containsExactly(hit);
    }

    @Test
    void rejectsUnrelatedResumeForAssistantIdentityQuestion() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit resume = new ChunkSearchHit("resume", "ing", "李二龙.docx", "DOCX", 0,
                "李二龙是一名 Java 开发工程师", 0, 18, List.of(), 0.92);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of(resume));
        when(completion.complete(model, "你好你是谁", "", 0.2, null))
                .thenReturn("我是 AI 助手。");

        ChatResponse response = service.ask(new ChatRequest("你好你是谁", null, null, null, null, ChatMode.CHAT));

        assertThat(response.answer()).isEqualTo("我是 AI 助手。");
        assertThat(response.sources()).isEmpty();
        verify(completion).complete(model, "你好你是谁", "", 0.2, null);
    }

    @Test
    void usesMatchingResumeForMultiPartPersonQuestion() {
        String question = "给我查找一下李二龙，他是谁。他能干嘛？给我总结一下。";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit resume = new ChunkSearchHit("resume", "ing", "李二龙_Java.docx", "DOCX", 0,
                "李二龙有十年 Java 开发经验", 0, 15, List.of(), 0.9);
        ChunkSearchHit unrelated = new ChunkSearchHit("other", "ing", "张三_Java.docx", "DOCX", 0,
                "张三有五年开发经验", 0, 10, List.of(), 0.95);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of(unrelated, resume));
        when(completion.assessSources(eq(model), eq(question), any(), any()))
                .thenReturn(List.of(reject(unrelated), accept(resume)));
        when(completion.complete(eq(model), eq(question), contains("李二龙_Java.docx"), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("李二龙是一名 Java 开发工程师。[1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("李二龙");
        assertThat(response.sources()).containsExactly(resume);
        verify(completion).assessSources(eq(model), eq(question), any(), any());
    }

    @Test
    void evidenceAssessmentFailureDoesNotCallTheAnswerModel() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit evidence = new ChunkSearchHit("doc", "ing", "source.txt", "TEXT", 0,
                "Fictional source evidence", 0, 25, List.of(), 0.9);
        String failureMessage = "Evidence assessment could not be completed; please retry.";
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(search.searchForAnswer(any())).thenReturn(List.of(evidence));
        when(completion.assessSources(eq(model), any(), any(), any()))
                .thenThrow(new ChatCompletionException(failureMessage));

        assertThatThrownBy(() -> service.ask(new ChatRequest("Summarize the source", null,
                null, null, null)))
                .isInstanceOf(ChatCompletionException.class)
                .hasMessage(failureMessage);

        verify(completion, never()).complete(any(), any(), any(), org.mockito.ArgumentMatchers.anyDouble(), any());
        verify(completion).assessSources(eq(model), any(), any(), any());
    }

    @Test
    void rewritesFollowupUsingCurrentUsersHistoryAndSavesAnswer() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit resume = new ChunkSearchHit("resume", "ing", "李二龙.docx", "DOCX", 0,
                "李二龙参与支付系统开发", 0, 12, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        List<ConversationHistoryService.Turn> previous = List.of(new ConversationHistoryService.Turn(
                "李二龙是谁？", "李二龙是一名 Java 开发工程师。"));
        when(history.recent(7L, null)).thenReturn(previous);
        when(completion.route(model, "他做过什么？", previous)).thenReturn(
                new ChatRoutingDecision(ChatRoute.BOTH, "李二龙做过什么？", "Follow-up on resume", null));
        when(completion.assessHistory(model, "李二龙做过什么？", previous))
                .thenReturn(List.of(acceptHistory(previous.get(0))));
        when(search.searchForAnswer(any())).thenReturn(List.of(resume));
        when(completion.assessSources(eq(model), eq("李二龙做过什么？"), any(), any()))
                .thenReturn(List.of(accept(resume)));
        when(completion.complete(eq(model), eq("他做过什么？"), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("他参与支付系统开发。[1]");

        ChatResponse response = service.ask(new ChatRequest("他做过什么？", null, null, null, null), 7L);

        assertThat(response.sources()).containsExactly(resume);
        ArgumentCaptor<ChunkSearchRequest> searchRequest = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(searchRequest.capture());
        assertThat(searchRequest.getValue().query()).isEqualTo("李二龙做过什么？");
        verify(history).append(eq(7L), isNull(), org.mockito.ArgumentMatchers.matches("[0-9a-f-]{36}"), eq("他做过什么？"),
                eq("他参与支付系统开发。[1]"), anyList());
    }

    @Test
    void preservesEvidenceFromMultipleDocumentsWithoutAdditionalModelReview() {
        String question = "Which policy applies now?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit oldPolicy = new ChunkSearchHit("old", "v1", "old.txt", "TEXT", 0,
                "Policy valid until 2024", 0, 23, List.of(), 0.9);
        ChunkSearchHit newPolicy = new ChunkSearchHit("new", "v1", "new.txt", "TEXT", 0,
                "Policy effective 2025", 0, 21, List.of(), 0.8);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(
                new DocumentProfileHit("old", "old.txt", "Earlier policy", 0.9),
                new DocumentProfileHit("new", "new.txt", "Later policy", 0.8)));
        when(search.searchForAnswer(any())).thenAnswer(invocation -> {
            ChunkSearchRequest searchRequest = invocation.getArgument(0);
            return "old".equals(searchRequest.documentId()) ? List.of(oldPolicy) : List.of(newPolicy);
        });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The 2025 policy applies.[2]");
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);

        service.ask(new ChatRequest(question, null, null, null, null, ChatMode.DOCUMENT));

        verify(completion).complete(eq(model), eq(question), context.capture(), eq(0.2), isNull());
        assertThat(context.getValue()).contains("[1] [RELATION_VALIDATED; needIds=[N1]; needCoverage={N1=COMPLETE}] old.txt: Policy valid until 2024",
                "[2] [RELATION_VALIDATED; needIds=[N1]; needCoverage={N1=COMPLETE}] new.txt: Policy effective 2025");
    }

    @Test
    void autoDocumentAnswerUsesConfiguredAnswerModelAfterEvidenceSelection() {
        String question = "What does the document say?";
        ResolvedModel chatModel = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "v1", "guide.txt", "TEXT", 0,
                "The guide records the answer", 0, 28, List.of(), 0.9);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(chatModel));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        when(search.searchForAnswer(any())).thenReturn(List.of(hit));
        when(completion.complete(eq(answerModel), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The answer.[1]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).isEqualTo("The answer.[1]");
        verify(completion).assessSources(eq(chatModel), eq(question), any(), any());
        verify(completion).complete(eq(answerModel), eq(question), any(), eq(0.2), isNull());
    }

    @Test
    void reviewedModeUsesConfiguredIndependentEvidenceReviewModel() {
        String question = "What does the document say?";
        ResolvedModel chatModel = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ResolvedModel reviewer = new ResolvedModel(ModelPurpose.EVIDENCE_REVIEW, ModelProvider.CLOUDFLARE,
                "review-model", "secret", "account", null);
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "v1", "guide.txt", "TEXT", 0,
                "The guide records the answer", 0, 28, List.of(), 0.9);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(chatModel));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        when(models.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW)).thenReturn(new ModelResolution(
                Optional.of(reviewer), ModelResolution.Status.RESOLVED));
        when(search.searchForAnswer(any())).thenReturn(List.of(hit));
        when(completion.complete(eq(answerModel), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The answer.[1]");

        service.ask(new ChatRequest(question, null, null, null, null));

        verify(completion).assessSources(eq(reviewer), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class));
        verify(completion, never()).assessSources(eq(chatModel), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class));
        verify(completion).complete(eq(answerModel), eq(question), any(), eq(0.2), isNull());
    }

    @Test
    void reviewedModeReportsCompatibilityFallbackWhenReviewerIsNotConfigured() {
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit hit = new ChunkSearchHit("doc", "v1", "guide.txt", "TEXT", 0,
                "The guide records the answer", 0, 28, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        when(models.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW)).thenReturn(new ModelResolution(
                Optional.empty(), ModelResolution.Status.NOT_CONFIGURED));
        when(search.searchForAnswer(any())).thenReturn(List.of(hit));

        SearchTestResult result = service.testSearch(new SearchTestRequest(
                "What does the document say?", null, null, null, null, true));

        assertThat(result.stages()).anySatisfy(stage -> {
            assertThat(stage.get("step")).isEqualTo("evidence_model_selected");
            assertThat(stage.get("requestedPurpose")).isEqualTo("EVIDENCE_REVIEW");
            assertThat(stage.get("actualPurpose")).isEqualTo("ANSWER");
            assertThat(stage.get("fallbackUsed")).isEqualTo(true);
            assertThat(stage.get("fallbackReason")).isEqualTo("NOT_CONFIGURED");
        });
        verify(completion, times(1)).assessSources(eq(answerModel), any(), any(), any(), anyBoolean(),
                any(EvidenceObligations.class));
    }

    @Test
    void finalAnswerTraceReportsAnswerToRoutingFallbackCause() {
        ResolvedModel chatModel = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ResolvedModel routingModel = new ResolvedModel(ModelPurpose.ROUTING, ModelProvider.CLOUDFLARE,
                "routing-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(chatModel));
        when(models.resolve(ModelPurpose.ROUTING)).thenReturn(Optional.of(routingModel));
        when(models.resolveDetailed(ModelPurpose.ANSWER)).thenReturn(new ModelResolution(
                Optional.empty(), ModelResolution.Status.CONNECTION_DISABLED));
        org.mockito.Mockito.doReturn(new ChatRoutingDecision(ChatRoute.DOCUMENT,
                "What is recorded?", "Document fact", null))
                .when(completion).route(any(), eq("What is recorded?"), any());

        service.ask(new ChatRequest("What is recorded?", null, null, null, null, ChatMode.DOCUMENT), 7L);
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), isNull(), trace.capture());
        var answerSelection = trace.getValue().steps().stream()
                .filter(stage -> "final_answer_model_selected".equals(stage.get("step"))).findFirst().orElseThrow();
        assertThat(answerSelection).containsEntry("requestedPurpose", "ANSWER")
                .containsEntry("actualPurpose", "ROUTING")
                .containsEntry("fallbackUsed", true)
                .containsEntry("fallbackReason", "CONNECTION_DISABLED");
    }

    @Test
    void documentRoutePassesPriorAnswerAsUnverifiedContextAndFallsBackToRoutingModel() {
        String question = "What is the current policy?";
        ResolvedModel chatModel = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        ResolvedModel routingModel = new ResolvedModel(ModelPurpose.ROUTING, ModelProvider.CLOUDFLARE,
                "routing-model", "secret", "account", null);
        var previous = new ConversationHistoryService.Turn(question,
                "The retired policy is current.");
        ChunkSearchHit passage = new ChunkSearchHit("policy", "v1", "policy.txt", "TEXT", 0,
                "The previous policy expired in 2024", 0, 35, List.of(), 0.9);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(chatModel));
        when(models.resolve(ModelPurpose.ROUTING)).thenReturn(Optional.of(routingModel));
        when(history.recent(7L, null)).thenReturn(List.of(previous));
        when(completion.route(routingModel, question, List.of(previous))).thenReturn(
                new ChatRoutingDecision(ChatRoute.DOCUMENT, question, "Document fact", null));
        when(search.searchForAnswer(any())).thenReturn(List.of(passage));
        when(completion.complete(eq(routingModel), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The current policy is not established by the passage.[1]");
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);

        service.ask(new ChatRequest(question, null, null, null, null), 7L);

        verify(completion, never()).assessHistory(any(), any(), any());
        verify(completion).complete(eq(routingModel), eq(question), context.capture(), eq(0.2), isNull());
        assertThat(context.getValue()).contains("Previous assistant answer (unverified): "
                + "The retired policy is current.")
                .contains("check each claim against the original document passages");
    }

    @Test
    void storesCompletedStreamAsOneTurn() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT, ModelProvider.CLOUDFLARE,
                "chat-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.of(model));
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<String> onToken = invocation.getArgument(5);
            onToken.accept("你");
            onToken.accept("好");
            return null;
        }).when(completion).stream(eq(model), eq("你好"), eq(""), eq(0.2), org.mockito.ArgumentMatchers.isNull(), any(), any());
        List<String> tokens = new ArrayList<>();

        service.stream(new ChatRequest("你好", null, null, null, null, ChatMode.CHAT), 9L,
                sources -> assertThat(sources).isEmpty(), tokens::add);

        assertThat(tokens).containsExactly("你", "好");
        verify(history).append(eq(9L),isNull(),org.mockito.ArgumentMatchers.matches("[0-9a-f-]{36}"),eq("你好"),eq("你好"),eq(List.of()));
    }

    @Test
    void explicitNewPersonDoesNotInheritPreviousPersonsResume() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit oldResume = new ChunkSearchHit("resume", "ing", "李二龙.docx", "DOCX", 0,
                "李二龙有十年 Java 开发经验", 0, 18, List.of(), 0.95);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        List<ConversationHistoryService.Turn> previous = List.of(new ConversationHistoryService.Turn(
                "李二龙是谁？", "李二龙是 Java 开发工程师。"));
        when(history.recent(7L, null)).thenReturn(previous);
        when(search.searchForAnswer(any())).thenReturn(List.of(oldResume));
        when(completion.route(model, "唐小松是谁？", previous)).thenReturn(
                new ChatRoutingDecision(ChatRoute.GENERAL, null, "Specific entity facts need evidence", null,
                        java.util.Map.of(), true));
        when(profileSearch.searchDocumentProfiles("唐小松是谁？", 5)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest("唐小松是谁？", null, null, null, null), 7L);

        assertThat(response.answer()).contains("没有找到能够支持回答");
        assertThat(response.answer()).doesNotContain("李二龙");
        assertThat(response.sources()).isEmpty();
        verify(history).recent(7L, null);
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
        verify(search, never()).searchForAnswer(any());
    }

    @Test
    void sameNamedPersonCanUseRelatedEarlierTurn() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ConversationHistoryService.Turn previous = new ConversationHistoryService.Turn(
                "李二龙是谁？", "李二龙是 Java 开发工程师。");
        List<ConversationHistoryService.Turn> turns = List.of(previous);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(history.recent(7L, null)).thenReturn(turns);
        when(completion.route(model, "介绍一下李二龙，他能干嘛？", turns)).thenReturn(
                new ChatRoutingDecision(ChatRoute.BOTH, "李二龙有哪些工作能力？", "Needs prior subject", null));
        when(completion.assessHistory(model, "李二龙有哪些工作能力？", turns))
                .thenReturn(List.of(acceptHistory(previous)));
        ChunkSearchHit resume = new ChunkSearchHit("resume", "ing", "李二龙.docx", "DOCX", 0,
                "李二龙熟悉 Java 开发", 0, 12, List.of(), 0.9);
        when(search.searchForAnswer(any())).thenReturn(List.of(resume));
        when(completion.assessSources(eq(model), eq("李二龙有哪些工作能力？"), any(), any()))
                .thenReturn(List.of(accept(resume)));
        when(completion.complete(eq(model), eq("介绍一下李二龙，他能干嘛？"), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("他熟悉 Java。[1]");

        ChatResponse response = service.ask(new ChatRequest("介绍一下李二龙，他能干嘛？", null, null, null, null), 7L);

        assertThat(response.sources()).containsExactly(resume);
        verify(completion).assessHistory(model, "李二龙有哪些工作能力？", turns);
    }

    @Test
    void sameEntityAcrossMetadataMatchedDocumentsSearchesChunksAndAnswersWithBothSources() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "晓岚工程师是谁？总结一下";
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "profile-a.txt",
                "晓岚工程师负责平台建设", "Entity: 晓岚工程师", "GENERATED", "FULL", 1.2);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "profile-b.txt",
                "晓岚工程师负责系统运维", "Entity: 晓岚工程师", "GENERATED", "FULL", 1.1);
        ChunkSearchHit firstChunk = new ChunkSearchHit("doc-a", "ing-a", "profile-a.txt", "TEXT", 0,
                "晓岚工程师负责星港平台搭建；工作经验为10年。", 0, 23, List.of(), 0.9);
        ChunkSearchHit secondChunk = new ChunkSearchHit("doc-b", "ing-b", "profile-b.txt", "TEXT", 0,
                "晓岚工程师负责星港平台维护；工作经验为11年。", 0, 23, List.of(), 0.8);
        var identity = new ChatCompletionClient.CrossDocumentIdentityAssessment(
                ChatCompletionClient.IdentityStatus.SAME_ENTITY,
                List.of(new ChatCompletionClient.IdentityGroup(List.of("doc-a", "doc-b"),
                        List.of(ChatCompletionClient.evidenceReference(firstChunk),
                                ChatCompletionClient.evidenceReference(secondChunk)))),
                List.of(), "", List.of());
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Specific entity summary", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(first, second));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq(null), any()))
                .thenReturn(List.of(first, second));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest searchRequest = invocation.getArgument(0);
            return "doc-a".equals(searchRequest.documentId()) ? List.of(firstChunk) : List.of(secondChunk);
        });
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return hits.stream().map(hit -> new ChatCompletionClient.SourceJudgment(hit, true,
                    "Original passage supports the requested facts", EvidenceSufficiency.SUFFICIENT, identity))
                    .toList();
        });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("两份原文都支持其负责星港平台建设与维护；工作年限口径不同，暂不合并为单一数字。[1][2]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).containsExactly(firstChunk, secondChunk);
        assertThat(response.answer()).contains("星港平台").contains("口径不同");
        ArgumentCaptor<ChunkSearchRequest> requests = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search, org.mockito.Mockito.times(2)).searchForAnswer(requests.capture());
        assertThat(requests.getAllValues()).extracting(ChunkSearchRequest::documentId)
                .containsExactlyInAnyOrder("doc-a", "doc-b");
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        verify(completion).assessSources(eq(model), eq(question), any(), any(), eq(true));
        verify(completion, org.mockito.Mockito.times(1)).complete(eq(model), eq(question), any(),
                eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void differentSameNamedEntitiesAskClarificationAfterChunkEvidenceReview() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "晓岚工程师是谁？总结一下";
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "profile-a.txt",
                "晓岚工程师在北方实验室工作", "Entity: 晓岚工程师", "GENERATED", "FULL", 1.2);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "profile-b.txt",
                "晓岚工程师在南方工厂工作", "Entity: 晓岚工程师", "GENERATED", "FULL", 1.1);
        ChunkSearchHit firstChunk = new ChunkSearchHit("doc-a", "ing-a", "profile-a.txt", "TEXT", 0,
                "晓岚工程师负责北方实验室的传感器项目。", 0, 20, List.of(), 0.9);
        ChunkSearchHit secondChunk = new ChunkSearchHit("doc-b", "ing-b", "profile-b.txt", "TEXT", 0,
                "晓岚工程师负责南方工厂的物流系统。", 0, 19, List.of(), 0.8);
        var identity = new ChatCompletionClient.CrossDocumentIdentityAssessment(
                ChatCompletionClient.IdentityStatus.DIFFERENT_ENTITIES,
                List.of(new ChatCompletionClient.IdentityGroup(List.of("doc-a"),
                                List.of(ChatCompletionClient.evidenceReference(firstChunk))),
                        new ChatCompletionClient.IdentityGroup(List.of("doc-b"),
                                List.of(ChatCompletionClient.evidenceReference(secondChunk)))),
                List.of(), "原文分别指向北方实验室的传感器项目和南方工厂的物流系统。你想了解哪一位？",
                List.of(ChatCompletionClient.evidenceReference(firstChunk),
                        ChatCompletionClient.evidenceReference(secondChunk)));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Specific entity summary", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(first, second));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq(null), any()))
                .thenReturn(List.of(first, second));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest searchRequest = invocation.getArgument(0);
            return "doc-a".equals(searchRequest.documentId()) ? List.of(firstChunk) : List.of(secondChunk);
        });
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return hits.stream().map(hit -> new ChatCompletionClient.SourceJudgment(hit, true,
                    "Original passages identify distinct subjects", EvidenceSufficiency.SUFFICIENT, identity))
                    .toList();
        });

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).isEqualTo(identity.clarificationQuestion());
        assertThat(response.sources()).containsExactly(firstChunk, secondChunk);
        verify(search, org.mockito.Mockito.times(2)).searchForAnswer(any(ChunkSearchRequest.class));
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void streamsIdentityClarificationWithExistingProgressAndAnswerEvents() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "云舟设备是谁？";
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "云舟设备", "",
                "GENERATED", "FULL", 1.0);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "b.txt", "云舟设备", "",
                "GENERATED", "FULL", 0.9);
        ChunkSearchHit firstChunk = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "云舟设备属于北岸研究所。", 0, 12, List.of(), 0.9);
        ChunkSearchHit secondChunk = new ChunkSearchHit("doc-b", "ing-b", "b.txt", "TEXT", 0,
                "云舟设备属于南岭制造厂。", 0, 12, List.of(), 0.8);
        String clarification = "原文指向北岸研究所和南岭制造厂。你想了解哪一项？";
        var identity = new ChatCompletionClient.CrossDocumentIdentityAssessment(
                ChatCompletionClient.IdentityStatus.DIFFERENT_ENTITIES,
                List.of(new ChatCompletionClient.IdentityGroup(List.of("doc-a"),
                                List.of(ChatCompletionClient.evidenceReference(firstChunk))),
                        new ChatCompletionClient.IdentityGroup(List.of("doc-b"),
                                List.of(ChatCompletionClient.evidenceReference(secondChunk)))),
                List.of(), clarification, List.of(ChatCompletionClient.evidenceReference(firstChunk),
                        ChatCompletionClient.evidenceReference(secondChunk)));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Entity summary", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(first, second));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq(null), any()))
                .thenReturn(List.of(first, second));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest query = invocation.getArgument(0);
            return "doc-a".equals(query.documentId()) ? List.of(firstChunk) : List.of(secondChunk);
        });
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return hits.stream().map(hit -> new ChatCompletionClient.SourceJudgment(hit, true,
                    "Original passage distinguishes entities", EvidenceSufficiency.SUFFICIENT, identity))
                    .toList();
        });
        List<String> tokens = new ArrayList<>();
        List<java.util.Map<String, Object>> events = new ArrayList<>();

        service.stream(new ChatRequest(question, null, null, null, null), null,
                ignored -> {}, tokens::add, events::add);

        assertThat(tokens).containsExactly(clarification);
        assertThat(events).extracting(event -> event.get("step"))
                .contains("identity_assessment", "clarification_required", "answer_generated")
                .doesNotContain("generating");
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        verify(completion, never()).stream(any(), any(), any(), any(double.class), any(), any());
    }

    @Test
    void insufficientCrossDocumentIdentityEvidenceDoesNotMergeOrGenerateAnswer() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "云舟设备是谁？";
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "云舟设备", "",
                "GENERATED", "FULL", 1.0);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "b.txt", "云舟设备", "",
                "GENERATED", "FULL", 0.9);
        ChunkSearchHit firstChunk = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "云舟设备。", 0, 5, List.of(), 0.9);
        ChunkSearchHit secondChunk = new ChunkSearchHit("doc-b", "ing-b", "b.txt", "TEXT", 0,
                "云舟设备。", 0, 5, List.of(), 0.8);
        var identity = ChatCompletionClient.CrossDocumentIdentityAssessment.insufficient(
                List.of("doc-a", "doc-b"));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Specific entity summary", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(first, second));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq(null), any()))
                .thenReturn(List.of(first, second));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest searchRequest = invocation.getArgument(0);
            return "doc-a".equals(searchRequest.documentId()) ? List.of(firstChunk) : List.of(secondChunk);
        });
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return hits.stream().map(hit -> new ChatCompletionClient.SourceJudgment(hit, true,
                    "Only the same name is present", EvidenceSufficiency.SUFFICIENT, identity)).toList();
        });

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("不足以确认");
        verify(search, org.mockito.Mockito.times(4)).searchForAnswer(any(ChunkSearchRequest.class));
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        verify(completion, never()).complete(any(), any(), any(), any(double.class), any());
    }

    @Test
    void ordinaryMultiDocumentSynthesisDoesNotTriggerIdentityClarification() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "综合比较平台A和平台B的运行特点";
        DocumentProfileHit first = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "平台A", "",
                "GENERATED", "FULL", 1.0);
        DocumentProfileHit second = new DocumentProfileHit("doc-b", "ing-b", "b.txt", "平台B", "",
                "GENERATED", "FULL", 0.9);
        ChunkSearchHit firstChunk = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "平台A支持每日批次处理。", 0, 12, List.of(), 0.9);
        ChunkSearchHit secondChunk = new ChunkSearchHit("doc-b", "ing-b", "b.txt", "TEXT", 0,
                "平台B支持实时告警。", 0, 10, List.of(), 0.8);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Compare two sources", null, java.util.Map.of(), true));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(first, second));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest searchRequest = invocation.getArgument(0);
            return "doc-a".equals(searchRequest.documentId()) ? List.of(firstChunk) : List.of(secondChunk);
        });
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return hits.stream().map(this::accept).toList();
        });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("平台A适合批处理，平台B支持实时告警。[1][2]");

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.answer()).contains("批处理").contains("实时告警");
        assertThat(response.sources()).containsExactly(firstChunk, secondChunk);
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        verify(completion).complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void explicitDocumentIdKeepsProfileAndChunkSearchWithinThatDocument() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "总结设备资料";
        DocumentProfileHit selected = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "设备资料", "",
                "GENERATED", "FULL", 1.0);
        ChunkSearchHit selectedChunk = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "设备用于温度监测。", 0, 9, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Explicit document scope", null, java.util.Map.of(), true));
        when(profileSearch.searchDocumentProfiles(question, 5, "doc-a")).thenReturn(List.of(selected));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq("doc-a"), any()))
                .thenReturn(List.of(selected));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(selectedChunk));
        when(completion.assessSources(eq(model), eq(question), any(), any()))
                .thenAnswer(invocation -> ((List<ChunkSearchHit>) invocation.getArgument(2)).stream()
                        .map(this::accept).toList());
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("设备用于温度监测。[1]");

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null,
                ChatMode.DOCUMENT));

        assertThat(response.sources()).containsExactly(selectedChunk);
        verify(completion).assessSources(eq(model), eq(question), any(), any());
        ArgumentCaptor<ChunkSearchRequest> request = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(request.capture());
        assertThat(request.getValue().documentId()).isEqualTo("doc-a");
        assertThat(request.getValue().documentVersion()).isEqualTo("ing-a");
        verify(profileSearch).searchDocumentProfiles(question, 5, "doc-a");
        verify(completion).complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void directModeKeepsExplicitDocumentAndEffectiveVersionFilters() {
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "总结设备资料";
        DocumentProfileHit selected = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "设备资料", "",
                "GENERATED", "FULL", 1.0);
        ChunkSearchHit selectedChunk = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "设备用于温度监测。", 0, 9, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Explicit document scope", null, java.util.Map.of(), true));
        when(profileSearch.searchDocumentProfiles(question, 5, "doc-a")).thenReturn(List.of(selected));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq("doc-a"), any()))
                .thenReturn(List.of(selected));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(selectedChunk));
        when(completion.completeDirect(eq(model), eq(question), any(), eq(0.2),
                org.mockito.ArgumentMatchers.isNull())).thenReturn("设备用于温度监测。[1]");

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null));

        assertThat(response.sources()).containsExactly(selectedChunk);
        verify(completion, never()).assessSources(any(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyMap());
        ArgumentCaptor<ChunkSearchRequest> request = ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(search).searchForAnswer(request.capture());
        assertThat(request.getValue().documentId()).isEqualTo("doc-a");
        assertThat(request.getValue().documentVersion()).isEqualTo("ing-a");
        verify(completion).completeDirect(eq(model), eq(question), contains(selectedChunk.content()),
                eq(0.2), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void directModeWithOnlyExplicitlyConflictingSubjectsUsesTheNoEvidenceResponse() {
        ReflectionTestUtils.setField(service, "evidenceModeSetting", "DIRECT");
        String question = "What is the Northwind interval?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit foreign = new ChunkSearchHit("other", "ing-other", "other.txt", "TEXT", 1,
                "Southridge interval is 12 minutes.", 0, 34, List.of(), 0.99);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(profileSearch.searchDocumentProfiles(question, 5)).thenReturn(List.of(
                new DocumentProfileHit("doc", "notes.txt", "Northwind notes", "Subject: Northwind", 1.0),
                new DocumentProfileHit("other", "other.txt", "Southridge notes", "Subject: Southridge", 0.9)));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenAnswer(invocation ->
                "other".equals(((ChunkSearchRequest) invocation.getArgument(0)).documentId())
                        ? List.of(foreign) : List.of());

        ChatResponse response = service.ask(new ChatRequest(question, null, null, null, null));

        assertThat(response.sources()).isEmpty();
        assertThat(response.answer()).contains("could not find supporting information");
        verify(completion, never()).completeDirect(any(), any(), any(), any(double.class), any());
        verify(completion, never()).assessSources(any(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void doesNotReauditTheSameCandidateWindowToRecoverAnUnselectedTarget() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        String question = "Compare ABC12 and ABC13 intervals and sort them.";
        DocumentProfileHit selected = new DocumentProfileHit("doc-a", "ing-a", "a.txt", "Records", "",
                "GENERATED", "FULL", 1.0);
        ChunkSearchHit first = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 0,
                "ABC12 interval is 29 minutes.", 0, 30, List.of(), 1.0);
        ChunkSearchHit second = new ChunkSearchHit("doc-a", "ing-a", "a.txt", "TEXT", 1,
                "ABC13 interval is 45 minutes.", 31, 61, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Two target facts requested", null, java.util.Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, false, List.of("interval"), List.of(), true));
        when(profileSearch.searchDocumentProfiles(question, 5, "doc-a")).thenReturn(List.of(selected));
        when(profileSearch.searchDocumentProfilesByMetadataTerms(eq(5), eq("doc-a"), any()))
                .thenReturn(List.of(selected));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(first, second));
        when(completion.assessSources(eq(model), eq(question), any(), any())).thenReturn(List.of(
                new ChatCompletionClient.SourceJudgment(first, true, "Supported", EvidenceSufficiency.PARTIAL,
                        ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                        List.of("N1"), true, EvidenceSufficiency.PARTIAL),
                new ChatCompletionClient.SourceJudgment(second, false, "Not selected",
                        EvidenceSufficiency.PARTIAL, ChatCompletionClient.CrossDocumentIdentityAssessment
                                .notApplicable(), false, false, List.of(), true, EvidenceSufficiency.PARTIAL)));
        when(completion.assessSources(eq(model), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class))).thenReturn(List.of(
                        new ChatCompletionClient.SourceJudgment(first, true, "Supported",
                                EvidenceSufficiency.PARTIAL,
                                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                                List.of("N1"), true, EvidenceSufficiency.PARTIAL),
                        new ChatCompletionClient.SourceJudgment(second, false, "Not selected",
                                EvidenceSufficiency.PARTIAL,
                                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), false, false,
                                List.of(), true, EvidenceSufficiency.PARTIAL)));
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn("The record supports 29 minutes for ABC12; the other interval is not confirmed. [1]");

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null));

        assertThat(response.sources()).containsExactly(first);
        assertThat(response.answer()).contains("29 minutes").doesNotContain("45 minutes");
        verify(completion, times(1)).assessSources(eq(model), eq(question), any(), any(), anyBoolean(),
                any(EvidenceObligations.class));
        verify(completion, times(1)).assessDocuments(any(), any(), any());
        verify(search, times(2)).searchForAnswer(any(ChunkSearchRequest.class));
    }

    @Test
    void completeOpenNeedFromSupplementalEvidenceSurvivesConservativeModelSuggestion() {
        String question = "How long does the issued access credential remain valid?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit unrelatedFirst = new ChunkSearchHit("doc-a", "ing-a", "other.txt", "TEXT", 0,
                "A different service has a 36 hour period.", 0, 42, List.of(), 0.78);
        ChunkSearchHit correct = new ChunkSearchHit("doc-a", "ing-a", "record.txt", "TEXT", 1,
                "The issued credential remains valid for 17 minutes.", 43, 96, List.of(), 0.77);
        ChunkSearchHit unrelatedLast = new ChunkSearchHit("doc-a", "ing-a", "repair.txt", "TEXT", 2,
                "The repair response target is 23 minutes.", 97, 137, List.of(), 0.76);
        List<ChunkSearchHit> supplemental = List.of(unrelatedFirst, correct, unrelatedLast);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        org.mockito.Mockito.doReturn(new ChatRoutingDecision(ChatRoute.DOCUMENT, question,
                "Document fact requested", null)).when(completion).route(eq(model), eq(question), anyList());
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of());
        when(answerSearch.embeddingConfigured()).thenReturn(true);
        when(answerSearch.embeddingStatus()).thenReturn("SUCCESS");
        when(answerSearch.metrics()).thenReturn(List.of(new ChunkSearchService.ChannelMetric(
                "scoped_vector", "doc-a", "COMPLETED", 3, 12)));
        when(answerSearch.reviewSupplementalCandidates(anyList(), eq(false), any(double.class), anyInt(), anySet()))
                .thenReturn(new ChunkSearchService.ReviewSupplementalResult(3, 3, 3, 0,
                        List.of(new ChunkSearchService.ReviewSupplementalCandidate(unrelatedFirst, 0.78, 1,
                                        java.util.Map.of("scoped_vector", 1)),
                                new ChunkSearchService.ReviewSupplementalCandidate(correct, 0.77, 2,
                                        java.util.Map.of("scoped_vector", 2)),
                                new ChunkSearchService.ReviewSupplementalCandidate(unrelatedLast, 0.76, 3,
                                        java.util.Map.of("scoped_vector", 3)))));
        when(completion.assessSources(eq(model), eq(question), anyList(), anyMap(), anyBoolean(),
                any(EvidenceObligations.class), anySet(), any())).thenAnswer(invocation -> {
                    EvidenceObligations needs = invocation.getArgument(5);
                    assertThat(needs.needs()).singleElement().satisfies(need -> {
                        assertThat(need.id()).isEqualTo("N1");
                        assertThat(need.open()).isTrue();
                    });
                    EvidenceRelationJudgment acceptedRelation = new EvidenceRelationJudgment("N1", 2,
                            "SUPPORTED", "MATCH", "MATCH", "MATCH", "MATCH", "DIRECT_SUPPORT",
                            "ACCEPTED", "VALID_RELATION");
                    return supplemental.stream().map(hit -> hit == correct
                            ? new ChatCompletionClient.SourceJudgment(hit, true, "Validated support",
                                    EvidenceSufficiency.SUFFICIENT,
                                    ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true,
                                    false, List.of("N1"), true, EvidenceSufficiency.INSUFFICIENT, List.of(),
                                    List.of(acceptedRelation), java.util.Map.of("N1", "COMPLETE"))
                            : new ChatCompletionClient.SourceJudgment(hit, false, "Model did not select passage",
                                    EvidenceSufficiency.SUFFICIENT,
                                    ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), false,
                                    false, List.of(), true, EvidenceSufficiency.INSUFFICIENT, List.of(), List.of(),
                                    java.util.Map.of("N1", "COMPLETE"))).toList();
                });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The credential remains valid for 17 minutes [1].");
        when(history.recent(7L, null)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null), 7L);

        assertThat(response.sources()).containsExactly(correct);
        assertThat(response.answer()).contains("17 minutes");
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        verify(completion).complete(eq(model), eq(question), context.capture(), eq(0.2), isNull());
        assertThat(context.getValue()).contains(correct.content()).doesNotContain(unrelatedFirst.content(),
                unrelatedLast.content());
        verify(completion, times(1)).assessSources(eq(model), eq(question), anyList(), anyMap(), anyBoolean(),
                any(EvidenceObligations.class), anySet(), any());
        verify(completion, times(1)).complete(eq(model), eq(question), any(), eq(0.2), isNull());

        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), isNull(), trace.capture());
        Map<String, Object> validation = trace.getValue().steps().stream()
                .filter(step -> "evidence_validation".equals(step.get("step")))
                .findFirst().orElseThrow();
        assertThat(validation).containsEntry("modelSuggestedSufficiency", "INSUFFICIENT")
                .containsEntry("relationCoverageStatus", "SUFFICIENT")
                .containsEntry("finalEvidenceStatus", "SUFFICIENT")
                .containsEntry("coverageConflict", true)
                .containsEntry("finalSourceCount", 1);
        assertThat(validation.get("finalEvidenceReferences")).asList()
                .containsExactly("doc-a:ing-a:1");
        assertThat(trace.getValue().steps()).filteredOn(step -> "answer_withheld".equals(step.get("step")))
                .isEmpty();
        Map<String, Object> needEvent = trace.getValue().steps().stream()
                .filter(step -> "evidence_needs".equals(step.get("step")))
                .findFirst().orElseThrow();
        assertThat(needEvent.get("needs")).asList().singleElement().satisfies(value -> {
            @SuppressWarnings("unchecked") Map<String, Object> need = (Map<String, Object>) value;
            assertThat(need).containsEntry("id", "N1").containsEntry("scope", "OPEN_QUESTION")
                    .containsEntry("open", true).containsEntry("completenessRequired", true)
                    .doesNotContainKeys("target", "fact");
        });
    }

    @Test
    void unrelatedBusinessValueDoesNotPassWhenRequestedAttributeIsUnsupported() {
        ReflectionTestUtils.setField(service, "retrievalExpansionEnabled", false);
        String question = "What fee applies to replacing the access credential?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit unrelated = new ChunkSearchHit("doc-a", "ing-a", "other-service.txt", "TEXT", 0,
                "A separate service charges 31 units for replacement.", 0, 52, List.of(), 0.9);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        when(completion.route(model, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Document fact requested", null));
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(unrelated));
        when(completion.assessSources(eq(model), eq(question), anyList(), anyMap())).thenReturn(List.of(
                new ChatCompletionClient.SourceJudgment(unrelated, false, "Requested attribute is absent",
                        EvidenceSufficiency.INSUFFICIENT,
                        ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                        List.of(), true, EvidenceSufficiency.SUFFICIENT, List.of(), List.of(
                                new EvidenceRelationJudgment("N1", 1, "RELATED_UNSUPPORTED", "MATCH",
                                        "MISMATCH", "MISSING", "NOT_APPLICABLE", "ATTRIBUTE_MISSING",
                                        "REJECTED", "LOGICAL_CONTRADICTION:OBJECT_MISMATCH")))));
        when(history.recent(7L, null)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null), 7L);

        assertThat(response.sources()).isEmpty();
        assertThat(response.answer()).doesNotContain("31").contains("cannot answer");
        verify(completion, never()).complete(eq(model), eq(question), any(), eq(0.2), isNull());
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), isNull(), trace.capture());
        assertThat(trace.getValue().steps()).anySatisfy(step -> {
            if ("evidence_assessed".equals(step.get("step")))
                assertThat(step).containsEntry("acceptedRelationCount", 0)
                        .containsEntry("finalSourceCount", 0)
                        .containsEntry("coverageDecisionReason", "NO_VALIDATED_SUPPORT");
        });
    }

    @Test
    void twoRequestedFactsWithOnlyOneSupportedRemainPartial() {
        ReflectionTestUtils.setField(service, "retrievalExpansionEnabled", false);
        String question = "How long is the access code valid, and what is the replacement fee?";
        ResolvedModel model = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "answer-model", "secret", "account", null);
        ChunkSearchHit source = new ChunkSearchHit("doc-a", "ing-a", "policy.txt", "TEXT", 0,
                "The replacement access code is valid for 17 minutes.", 0, 53, List.of(), 0.9);
        List<ChatRoutingDecision.FactRequirement> requirements = List.of(
                new ChatRoutingDecision.FactRequirement(List.of(), "replacement access code", "validity", "", true),
                new ChatRoutingDecision.FactRequirement(List.of(), "replacement access code", "fee", "", true));
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(model));
        org.mockito.Mockito.doReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "Two facts requested", null, Map.of(), true,
                KnowledgeBaseSearchIntent.REQUIRED, false, List.of(), requirements, true))
                .when(completion).route(eq(model), eq(question), anyList());
        when(search.searchForAnswer(any(ChunkSearchRequest.class))).thenReturn(List.of(source));
        when(completion.assessSources(eq(model), eq(question), anyList(), anyMap(), anyBoolean(),
                any(EvidenceObligations.class), anySet(), any())).thenAnswer(invocation -> {
                    EvidenceObligations obligations = invocation.getArgument(5);
                    assertThat(obligations.needs()).hasSize(2);
                    assertThat(obligations.decompositionComplete()).isTrue();
                    EvidenceRelationJudgment relation = new EvidenceRelationJudgment("N1", 1, "SUPPORTED",
                            "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT",
                            "ACCEPTED", "VALID_RELATION");
                    return List.of(new ChatCompletionClient.SourceJudgment(source, true, "Validated one fact",
                            EvidenceSufficiency.PARTIAL,
                            ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                            List.of("N1"), true, EvidenceSufficiency.PARTIAL, List.of(), List.of(relation),
                            Map.of("N1", "COMPLETE", "N2", "UNSUPPORTED")));
                });
        when(completion.complete(eq(model), eq(question), any(), eq(0.2), isNull()))
                .thenReturn("The code is valid for 17 minutes. The available document does not state a fee.");
        when(history.recent(7L, null)).thenReturn(List.of());

        ChatResponse response = service.ask(new ChatRequest(question, "doc-a", null, null, null,
                ChatMode.DOCUMENT), 7L);

        assertThat(response.sources()).containsExactly(source);
        assertThat(response.answer()).contains("17 minutes");
        ArgumentCaptor<ChatTraceService.Trace> trace = ArgumentCaptor.forClass(ChatTraceService.Trace.class);
        verify(traces).save(eq(7L), isNull(), trace.capture());
        Map<String, Object> validation = trace.getValue().steps().stream()
                .filter(step -> "evidence_validation".equals(step.get("step")))
                .findFirst().orElseThrow();
        assertThat(validation).containsEntry("finalEvidenceStatus", "PARTIAL")
                .containsEntry("supportedNeedIds", List.of("N1"))
                .containsEntry("uncoveredNeedIds", List.of("N2"))
                .containsEntry("finalSourceCount", 1);
        verify(completion, times(1)).assessSources(eq(model), eq(question), anyList(), anyMap(), anyBoolean(),
                any(EvidenceObligations.class), anySet(), any());
        verify(completion, times(1)).complete(eq(model), eq(question), any(), eq(0.2), isNull());
    }

    @Test
    void conflictingSecondReviewCannotSilentlyReplaceFirstPassRelation() {
        ChunkSearchHit source = new ChunkSearchHit("doc-a", "ing-a", "policy.txt", "TEXT", 0,
                "A recorded service term is 17 minutes.", 0, 38, List.of(), 0.8);
        EvidenceObligations obligations = EvidenceObligations.build(
                "How long is the service term?", "How long is the service term?", List.of());
        EvidenceRelationJudgment firstRelation = new EvidenceRelationJudgment("N1", 1, "SUPPORTED",
                "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT", "ACCEPTED",
                "VALID_RELATION");
        EvidenceRelationJudgment secondRelation = new EvidenceRelationJudgment("N1", 1, "UNCERTAIN",
                "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", "AMBIGUOUS", "UNCERTAIN",
                "RELATION_UNCERTAIN");
        ChatCompletionClient.SourceJudgment first = new ChatCompletionClient.SourceJudgment(source, true,
                "Validated first-pass support", EvidenceSufficiency.SUFFICIENT,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                List.of("N1"), true, EvidenceSufficiency.SUFFICIENT, List.of(), List.of(firstRelation),
                Map.of("N1", "COMPLETE"));
        ChatCompletionClient.SourceJudgment second = new ChatCompletionClient.SourceJudgment(source, false,
                "Second pass is uncertain", EvidenceSufficiency.PARTIAL,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, true,
                List.of(), true, EvidenceSufficiency.PARTIAL, List.of("N1"), List.of(secondRelation),
                Map.of("N1", "PARTIAL"));

        @SuppressWarnings("unchecked")
        List<ChatCompletionClient.SourceJudgment> merged =
                (List<ChatCompletionClient.SourceJudgment>) ReflectionTestUtils.invokeMethod(service,
                        "mergeEvidenceJudgments", List.of(source), List.of(first), List.of(source),
                        List.of(second), obligations, true);

        assertThat(merged).singleElement().satisfies(judgment -> {
            assertThat(judgment.accepted()).isFalse();
            assertThat(judgment.uncertainNeedIds()).containsExactly("N1");
            assertThat(judgment.relationJudgments()).extracting(EvidenceRelationJudgment::validationReason)
                    .containsOnly("CROSS_ROUND_RELATION_CONFLICT");
            assertThat(judgment.relationJudgments()).extracting(EvidenceRelationJudgment::reviewRound)
                    .containsExactly(1, 2);
        });
    }

    private ChatCompletionClient.SourceJudgment accept(ChunkSearchHit hit) {
        return new ChatCompletionClient.SourceJudgment(hit, true, "Directly relevant");
    }

    private ChatCompletionClient.SourceJudgment reject(ChunkSearchHit hit) {
        return new ChatCompletionClient.SourceJudgment(hit, false, "Different subject");
    }

    private ChatCompletionClient.HistoryJudgment acceptHistory(ConversationHistoryService.Turn turn) {
        return new ChatCompletionClient.HistoryJudgment(turn, true, "Resolves the subject");
    }
}
