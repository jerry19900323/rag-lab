package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SearchTestServiceTest {
    private final ElasticsearchChunkSearch es = mock(ElasticsearchChunkSearch.class);
    private final EmbeddingService embedding = mock(EmbeddingService.class);
    private final EmbeddingService.SearchSession embeddingSession = mock(EmbeddingService.SearchSession.class);
    private final ChunkSearchService chunks = new ChunkSearchService(es, embedding);
    private final ModelSelectionResolver models = mock(ModelSelectionResolver.class);
    private final ChatCompletionClient model = mock(ChatCompletionClient.class);
    private final ConversationHistoryService history = mock(ConversationHistoryService.class);
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final ChatTraceService traces = mock(ChatTraceService.class);
    private final ChatService service = new ChatService(chunks, models, model, history,
            documents, traces, es);

    @Test
    void noVectorAndNoEvidenceReturnsActualLexicalOrderWithoutAnswerOrHistory() {
        setup("question", true);
        ChunkSearchHit hit = hit();
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(hit), request.page(), request.size(), 1);
        });

        SearchTestResult result = service.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, false));

        assertThat(result.outcome()).isEqualTo("MATCHED");
        assertThat(result.candidates()).containsExactly(hit);
        assertThat(result.evidenceSufficiency()).isEqualTo("NOT_EXECUTED");
        assertThat(result.rankings()).hasSize(1);
        assertThat(result.rankings().get(0).vectorStatus()).isEqualTo("NOT_EXECUTED");
        verify(model, never()).assessSources(any(), any(), any(), any(), anyBoolean());
        verify(model, never()).assessSources(any(), any(), any(), any(), anyBoolean(),
                org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class));
        verify(model, never()).complete(any(), any(), any(), anyDouble(), any());
        verify(history, never()).append(any(Long.class), any(), any(), any());
    }

    @Test
    void omittedTopKUsesConfiguredDefaultAndExplicitTopKOverridesIt() {
        setup("question", true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "defaultTopK", 2);
        List<Integer> requestedSizes = new java.util.ArrayList<>();
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            requestedSizes.add(request.size());
            return PagedResult.of(List.of(hit()), request.page(), request.size(), 1);
        });

        service.testSearch(new SearchTestRequest("question", null, null, null, null, false));
        service.testSearch(new SearchTestRequest("question", null, null, null, 3, false));

        assertThat(requestedSizes).containsExactly(2, 3);
    }

    @Test
    void realMissIsDistinctFromSkippedAssessment() {
        setup("question", false);
        SearchTestResult result = service.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, true));
        assertThat(result.outcome()).isEqualTo("NO_MATCH");
        assertThat(result.evidenceAssessmentExecuted()).isFalse();
        assertThat(result.selectedDocuments()).isEmpty();
    }

    @Test
    void rejectedEvidenceIsDistinctFromNoMatch() {
        setup("question", true);
        ChunkSearchHit hit = hit();
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(hit), request.page(), request.size(), 1);
        });
        when(model.assessSources(any(), any(), any(), any(), anyBoolean(),
                org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class)))
                .thenReturn(List.of(new ChatCompletionClient.SourceJudgment(hit, false, "not enough")));
        SearchTestResult result = service.testSearch(new SearchTestRequest(
                "question", null, null, null, 10, true));
        assertThat(result.outcome()).isEqualTo("EVIDENCE_NOT_ACCEPTED");
        assertThat(result.candidates()).containsExactly(hit);
        assertThat(result.sources()).isEmpty();
        assertThat(result.evidenceAssessmentExecuted()).isTrue();
    }

    @Test
    void failedCandidatePathIsReportedAsTechnicalFailure() {
        setup("question", false);
        when(es.searchDocumentProfiles("question", 5))
                .thenThrow(new IllegalStateException("search unavailable"));
        SearchTestResult result = service.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, false));
        assertThat(result.outcome()).isEqualTo("TECHNICAL_FAILURE");
        assertThat(result.stages()).anySatisfy(stage ->
                assertThat(stage.get("step")).isEqualTo("document_candidate_search_failed"));
    }

    @Test
    void scopedTestAndFormalAnswerUseSameCandidateAndChunkRanking() {
        String base = "11111111-1111-1111-1111-111111111111";
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(chunks, models, model, history, documents, traces, es,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(scopes.resolve(base, null, null)).thenReturn(List.of("doc"));
        setup("question", false);
        DocumentProfileHit profile = new DocumentProfileHit("doc", "ing", "file.txt", "summary", "",
                "GENERATED", "FULL", 1.0);
        when(documents.findDocument("doc")).thenReturn(Optional.of(new DocumentSummary(
                "doc", "file.txt", "TEXT", "hash", 4, 1, "ing", "COMPLETED",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        when(es.searchDocumentProfiles("question", 5, null, java.util.Map.of(), List.of("doc")))
                .thenReturn(List.of(profile));
        when(model.assessDocuments(any(), any(), any()))
                .thenReturn(List.of(new ChatCompletionClient.DocumentJudgment(profile, true, "matches")));
        ChunkSearchHit hit = hit();
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(hit), request.page(), request.size(), 1);
        });
        when(model.assessSources(any(), any(), any(), any(), anyBoolean(),
                org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class)))
                .thenAnswer(invocation -> acceptedForNeeds(List.of(hit), invocation.getArgument(5)));
        when(model.complete(any(), any(), any(), anyDouble(),
                org.mockito.ArgumentMatchers.nullable(Integer.class))).thenReturn("answer [1]");

        SearchTestResult diagnostic = scoped.testSearch(new SearchTestRequest(
                "question", base, null, null, 5, true));
        ChatResponse formal = scoped.ask(new ChatRequest("question", null, 5, null, null,
                ChatMode.DOCUMENT, null, base, null));

        assertThat(diagnostic.candidates()).containsExactly(hit);
        assertThat(diagnostic.sources()).containsExactly(hit);
        assertThat(formal.sources()).containsExactlyElementsOf(diagnostic.sources());
        assertThat(diagnostic.stages()).anySatisfy(stage ->
                assertThat(stage.get("step")).isEqualTo("scoped_retrieval"));
        verify(es, org.mockito.Mockito.times(2)).searchDocumentProfiles(
                "question", 5, null, java.util.Map.of(), List.of("doc"));
    }

    @Test
    void emptyAuthorizedScopeDoesNotFallBackToUnfilteredProfileSearch() {
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(chunks, models, model, history, documents, traces, es,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(scopes.resolve(7L, null, null, null)).thenReturn(List.of());
        setup("question", false);

        SearchTestResult result = scoped.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, false), 7L);

        assertThat(result.effectiveDocumentIds()).isEmpty();
        assertThat(result.outcome()).isEqualTo("NO_MATCH");
        verify(es, never()).searchDocumentProfiles(any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.nullable(String.class), any(), any());
    }

    @Test
    void globalKeywordEvidenceSurvivesEmptyDocumentCandidates() {
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(chunks, models, model, history, documents, traces, es,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(scopes.resolve(7L, null, null, null)).thenReturn(List.of("outside"));
        when(documents.findDocument("outside")).thenReturn(Optional.of(new DocumentSummary(
                "outside", "outside.txt", "TEXT", "hash", 4, 1, "current", "COMPLETED",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        setup("question", false);
        ChunkSearchHit found = new ChunkSearchHit("outside", "current", "outside.txt", "TEXT",
                0, "answer", 0, 6, List.of(), 1.0);
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(found), request.page(), request.size(), 1);
        });
        when(model.assessSources(any(), any(), any(), any(), anyBoolean(),
                org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class)))
                .thenAnswer(invocation -> acceptedForNeeds(List.of(found), invocation.getArgument(5)));

        SearchTestResult result = scoped.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, true), 7L);

        assertThat(result.candidates()).containsExactly(found);
        assertThat(result.sources()).containsExactly(found);
        org.mockito.ArgumentCaptor<ChunkSearchRequest> request =
                org.mockito.ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(es).search(request.capture());
        assertThat(request.getValue().documentId()).isNull();
        assertThat(request.getValue().scopeVersions()).containsEntry("outside", "current");
    }

    @Test
    void globalVectorUsesTheAuthorizedCurrentVersionWhenProfilesAreEmpty() {
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(chunks, models, model, history, documents, traces, es,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(scopes.resolve(7L, null, null, null)).thenReturn(List.of("outside"));
        when(documents.findDocument("outside")).thenReturn(Optional.of(new DocumentSummary(
                "outside", "outside.txt", "TEXT", "hash", 4, 1, "current", "COMPLETED",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        setup("question", false);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("model");
        when(embeddingSession.embed("question")).thenReturn(List.of(0.5f));
        ChunkSearchHit found = new ChunkSearchHit("outside", "current", "outside.txt", "TEXT",
                0, "answer", 0, 6, List.of(), 0.95);
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(), request.page(), request.size(), 0);
        });
        when(es.searchByVector(any(ChunkSearchRequest.class), any(), any())).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            return PagedResult.of(List.of(found), request.page(), request.size(), 1);
        });

        SearchTestResult result = scoped.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, false), 7L);

        assertThat(result.candidates()).containsExactly(found);
        verify(embeddingSession).embed("question");
        org.mockito.ArgumentCaptor<ChunkSearchRequest> request =
                org.mockito.ArgumentCaptor.forClass(ChunkSearchRequest.class);
        verify(es).searchByVector(request.capture(), any(), any());
        assertThat(request.getValue().scopeVersions()).containsEntry("outside", "current");
    }

    @Test
    void globalChunkOutsideSelectedProfileReachesEvidenceAssessment() {
        DocumentScopeService scopes = mock(DocumentScopeService.class);
        ChatService scoped = new ChatService(chunks, models, model, history, documents, traces, es,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(), scopes);
        when(scopes.resolve(7L, null, null, null)).thenReturn(List.of("selected", "outside"));
        for (String id : List.of("selected", "outside"))
            when(documents.findDocument(id)).thenReturn(Optional.of(new DocumentSummary(
                    id, id + ".txt", "TEXT", "hash", 4, 1, "current", "COMPLETED",
                    java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        setup("question", false);
        DocumentProfileHit profile = new DocumentProfileHit("selected", "current", "selected.txt",
                "summary", "", "GENERATED", "FULL", 1.0);
        when(es.searchDocumentProfiles("question", 5, null, java.util.Map.of(),
                List.of("selected", "outside"))).thenReturn(List.of(profile));
        when(model.assessDocuments(any(), any(), any())).thenReturn(List.of(
                new ChatCompletionClient.DocumentJudgment(profile, true, "selected")));
        ChunkSearchHit selected = new ChunkSearchHit("selected", "current", "selected.txt", "TEXT",
                0, "other", 0, 5, List.of(), 1.0);
        ChunkSearchHit outside = new ChunkSearchHit("outside", "current", "outside.txt", "TEXT",
                0, "answer", 0, 6, List.of(), 1.0);
        when(es.search(any(ChunkSearchRequest.class))).thenAnswer(invocation -> {
            ChunkSearchRequest request = invocation.getArgument(0);
            List<ChunkSearchHit> hits = request.documentId() == null
                    ? List.of(outside, selected) : List.of(selected);
            return PagedResult.of(hits, request.page(), request.size(), hits.size());
        });
        when(model.assessSources(any(), any(), any(), any(), anyBoolean(),
                org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class))).thenAnswer(invocation -> {
            List<ChunkSearchHit> hits = invocation.getArgument(2);
            return acceptedForNeeds(hits, invocation.getArgument(5));
        });

        SearchTestResult result = scoped.testSearch(new SearchTestRequest(
                "question", null, null, null, 5, true), 7L);

        assertThat(result.candidates()).contains(outside, selected);
        assertThat(result.sources()).contains(outside);
        verify(model).assessSources(any(), any(),
                org.mockito.ArgumentMatchers.argThat(hits -> ((List<ChunkSearchHit>) hits).contains(outside)),
                any(), anyBoolean(), org.mockito.ArgumentMatchers.any(EvidenceObligations.class),
                org.mockito.ArgumentMatchers.any(java.util.Set.class),
                org.mockito.ArgumentMatchers.any(java.util.function.Consumer.class));
    }

    private void setup(String question, boolean profile) {
        ResolvedModel answer = new ResolvedModel(ModelPurpose.ANSWER, ModelProvider.CLOUDFLARE,
                "model", "secret", "account", null);
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answer));
        when(models.resolve(ModelPurpose.ROUTING)).thenReturn(Optional.of(answer));
        when(model.route(answer, question, List.of())).thenReturn(new ChatRoutingDecision(
                ChatRoute.DOCUMENT, question, "test", null));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        if (profile) {
            DocumentProfileHit value = new DocumentProfileHit("doc", "ing", "file.txt", "summary", "",
                    "GENERATED", "FULL", 1.0);
            when(es.searchDocumentProfiles(question, 5)).thenReturn(List.of(value));
            when(model.assessDocuments(answer, question, List.of(value)))
                    .thenReturn(List.of(new ChatCompletionClient.DocumentJudgment(value, true, "matches")));
        }
    }

    private static List<ChatCompletionClient.SourceJudgment> acceptedForNeeds(
            List<ChunkSearchHit> hits, EvidenceObligations obligations) {
        List<String> needIds = obligations.needs().stream().map(EvidenceObligations.Need::id).toList();
        return hits.stream().map(hit -> new ChatCompletionClient.SourceJudgment(hit, true, "supported",
                EvidenceSufficiency.SUFFICIENT,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                needIds, true, EvidenceSufficiency.SUFFICIENT, List.of())).toList();
    }

    private ChunkSearchHit hit() {
        return new ChunkSearchHit("doc", "ing", "file.txt", "TEXT", 0, "text", 0, 4, List.of(), 1.0);
    }
}
