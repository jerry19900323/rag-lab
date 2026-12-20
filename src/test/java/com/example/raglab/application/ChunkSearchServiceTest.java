package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.ArgumentMatchers.any;
import org.junit.jupiter.api.Test;

class ChunkSearchServiceTest {
    private final ElasticsearchChunkSearch search = mock(ElasticsearchChunkSearch.class);
    private final EmbeddingService embedding = mock(EmbeddingService.class);
    private final EmbeddingService.SearchSession embeddingSession = mock(EmbeddingService.SearchSession.class);
    private final ChunkSearchService service = new ChunkSearchService(search, embedding);

    @Test
    void fourChannelsFuseByBestRankPerMethodWithoutDuplicatingChunks() {
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("question")).thenReturn(List.of(0.5f));
        when(embeddingSession.modelKey()).thenReturn("model");
        ChunkSearchHit shared = new ChunkSearchHit("first", "current", "first.txt", "TEXT",
                0, "shared", 0, 6, List.of(), 0.95);
        ChunkSearchHit globalOnly = new ChunkSearchHit("second", "current", "second.txt", "TEXT",
                0, "outside", 0, 7, List.of(), 0.94);
        ChunkSearchRequest scoped = new ChunkSearchRequest("question", "first", "current", 0, 5,
                java.util.Map.of());
        ChunkSearchRequest global = new ChunkSearchRequest("question", null, null, 0, 10,
                java.util.Map.of(), List.of("first", "second"),
                java.util.Map.of("first", "current", "second", "current"));
        when(search.search(scoped)).thenReturn(PagedResult.of(List.of(shared), 0, 5, 1));
        when(search.searchByVector(scoped, List.of(0.5f), "model"))
                .thenReturn(PagedResult.of(List.of(shared), 0, 5, 1));
        when(search.search(global)).thenReturn(PagedResult.of(List.of(shared, globalOnly), 0, 10, 2, "Eq"));
        when(search.searchByVector(global, List.of(0.5f), "model"))
                .thenReturn(PagedResult.of(List.of(globalOnly, shared), 0, 10, 2, "Eq"));

        var session = service.answerSearchSession("question");
        var globalSearch = session.startGlobal(global);
        List<ChunkSearchHit> selected = session.search(scoped);
        List<ChunkSearchHit> result = session.fuse(selected, globalSearch.lexical().join(),
                globalSearch.semantic().join(), 5);

        assertThat(result).containsExactly(shared, globalOnly);
        assertThat(session.fusionDiagnostics())
                .containsEntry("rrfConstant", 60)
                .containsEntry("keywordEffectiveCount", 2)
                .containsEntry("vectorEffectiveCount", 2)
                .containsEntry("bothCount", 2)
                .containsEntry("selectedCount", 2)
                .containsEntry("vectorThreshold", 0.8);
        List<?> details = (List<?>) session.fusionDiagnostics().get("candidateDetails");
        assertThat(details).hasSize(2);
        Map<?, ?> firstDetail = (Map<?, ?>) details.get(0);
        assertThat(firstDetail.get("documentId")).isEqualTo("first");
        assertThat(firstDetail.get("effectiveKeywordRank")).isEqualTo(1);
        assertThat(firstDetail.get("effectiveVectorRank")).isEqualTo(1);
        assertThat(firstDetail.get("finalRank")).isEqualTo(1);
        assertThat(firstDetail.get("selected")).isEqualTo(true);
        assertThat(globalSearch.metric(false)).satisfies(metric -> {
            assertThat(metric.status()).isEqualTo("COMPLETED");
            assertThat(metric.esRequestCount()).isEqualTo(1);
            assertThat(metric.count()).isEqualTo(2);
            assertThat(metric.totalHits()).isEqualTo(2L);
            assertThat(metric.totalHitsRelation()).isEqualTo("Eq");
        });
        assertThat(globalSearch.metric(true)).satisfies(metric -> {
            assertThat(metric.status()).isEqualTo("COMPLETED");
            assertThat(metric.k()).isEqualTo(10);
            assertThat(metric.numCandidates()).isEqualTo(100);
        });
        assertThat(session.metrics()).extracting(ChunkSearchService.ChannelMetric::channel)
                .containsExactlyInAnyOrder("scoped_keyword", "scoped_vector");
        assertThat(session.embeddingCallCount()).isEqualTo(1);
        assertThat(session.embeddingDimensions()).isEqualTo(1);
        assertThat(session.embeddingTaskDurationMs()).isGreaterThanOrEqualTo(0);
        verify(embeddingSession, times(1)).embed("question");
        verify(search, times(1)).search(global);
        verify(search, times(1)).searchByVector(global, List.of(0.5f), "model");
        verify(search, times(1)).search(scoped);
        verify(search, times(1)).searchByVector(scoped, List.of(0.5f), "model");
    }

    @Test
    void reportsVectorThresholdDropsWithoutChangingFusionBehavior() {
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        var session = service.answerSearchSession("question");
        ChunkSearchHit weak = new ChunkSearchHit("weak", "current", "weak.txt", "TEXT",
                0, "weak", 0, 4, List.of(), 0.79);

        assertThat(session.fuse(List.of(), List.of(), List.of(weak), 5)).isEmpty();

        assertThat(session.fusionDiagnostics())
                .containsEntry("vectorThreshold", 0.8)
                .containsEntry("vectorUniqueCountBeforeThreshold", 1)
                .containsEntry("vectorUniqueCountAfterThreshold", 0)
                .containsEntry("vectorUniqueThresholdFilteredCount", 1L);
    }

    @Test
    void recoversOnlyBoundedFiniteLowScoreCandidatesFromSuccessfulScopes() {
        ChunkSearchService configured = new ChunkSearchService(search, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, true, 0.75, 3));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("question")).thenReturn(List.of(0.1f));
        when(embeddingSession.modelKey()).thenReturn("model");
        ChunkSearchHit first = hit("doc-a", "version-a", 0, 0.77);
        ChunkSearchHit second = hit("doc-b", "version-b", 0, 0.76);
        ChunkSearchHit belowFallback = hit("doc-c", "version-c", 0, 0.749);
        ChunkSearchRequest request = new ChunkSearchRequest("question", "doc-a", "version-a", 0, 5,
                Map.of());
        when(search.search(request)).thenReturn(PagedResult.of(List.of(), 0, 5, 0));
        when(search.searchByVector(request, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(first, second, belowFallback), 0, 5, 3));

        var session = configured.answerSearchSession("question");
        session.search(request);
        ChunkSearchService.VectorFallbackResult result = session.vectorFallbackCandidates(List.of(), false, 3);

        assertThat(result.rawCandidateCount()).isEqualTo(3);
        assertThat(result.uniqueVectorCandidateCount()).isEqualTo(3);
        assertThat(result.eligibleFallbackCandidateCount()).isEqualTo(2);
        assertThat(result.candidates()).extracting(candidate -> candidate.hit())
                .containsExactly(first, second);
        assertThat(result.candidates()).extracting(candidate -> candidate.channelRanks().get("scoped_vector"))
                .containsExactly(1, 2);
        assertThat(result.candidates()).allSatisfy(candidate -> assertThat(candidate.eligible()).isTrue());
        verify(search, times(1)).searchByVector(request, List.of(0.1f), "model");
        verify(embeddingSession, times(1)).embed("question");
    }

    @Test
    void deduplicatesGlobalAndScopedVectorHitsByVersionAndKeepsHighestRawScore() {
        ChunkSearchService configured = new ChunkSearchService(search, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, true, 0.75, 3));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("question")).thenReturn(List.of(0.1f));
        when(embeddingSession.modelKey()).thenReturn("model");
        ChunkSearchHit global = hit("doc-a", "version-a", 2, 0.76);
        ChunkSearchHit scoped = hit("doc-a", "version-a", 2, 0.77);
        ChunkSearchRequest globalRequest = new ChunkSearchRequest("question", null, null, 0, 10,
                Map.of(), List.of("doc-a"), Map.of("doc-a", "version-a"));
        ChunkSearchRequest scopedRequest = new ChunkSearchRequest("question", "doc-a", "version-a", 0, 5,
                Map.of());
        when(search.search(globalRequest)).thenReturn(PagedResult.of(List.of(), 0, 10, 0));
        when(search.searchByVector(globalRequest, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(global), 0, 10, 1));
        when(search.search(scopedRequest)).thenReturn(PagedResult.of(List.of(), 0, 5, 0));
        when(search.searchByVector(scopedRequest, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(scoped), 0, 5, 1));

        var session = configured.answerSearchSession("question");
        var globalRetrieval = session.startGlobal(globalRequest);
        session.search(scopedRequest);
        ChunkSearchService.VectorFallbackResult result = session.vectorFallbackCandidates(
                globalRetrieval.semantic().join(), true, 3);

        assertThat(result.rawCandidateCount()).isEqualTo(2);
        assertThat(result.uniqueVectorCandidateCount()).isEqualTo(1);
        assertThat(result.candidates()).hasSize(1);
        assertThat(result.candidates().get(0).hit()).isSameAs(scoped);
        assertThat(result.candidates().get(0).rawScore()).isEqualTo(0.77);
        assertThat(result.candidates().get(0).channelRanks())
                .containsEntry("global_vector", 1).containsEntry("scoped_vector", 1);
        assertThat(session.fuse(List.of(), List.of(), globalRetrieval.semantic().join(), 5)).isEmpty();
        verify(search, times(1)).searchByVector(globalRequest, List.of(0.1f), "model");
        verify(search, times(1)).searchByVector(scopedRequest, List.of(0.1f), "model");
    }

    @Test
    void excludesNormalThresholdBoundaryAndNonFiniteScoresFromFallback() {
        ChunkSearchService configured = new ChunkSearchService(search, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, true, 0.75, 3));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        var session = configured.answerSearchSession("question");
        List<ChunkSearchHit> raw = List.of(hit("normal", "v1", 0, 0.8),
                hit("invalid", "v1", 0, Double.NaN), hit("low", "v1", 0, 0.75));

        ChunkSearchService.VectorFallbackResult result = session.vectorFallbackCandidates(raw, true, 3);

        assertThat(result.rawCandidateCount()).isEqualTo(3);
        assertThat(result.atOrAboveNormalThresholdCount()).isEqualTo(1);
        assertThat(result.invalidScoreCount()).isEqualTo(1);
        assertThat(result.eligibleFallbackCandidateCount()).isEqualTo(1);
        assertThat(result.candidates()).extracting(candidate -> candidate.hit().documentId())
                .containsExactly("low");
        assertThat(result.diagnostics()).extracting(ChunkSearchService.VectorFallbackCandidate::reason)
                .contains("AT_OR_ABOVE_NORMAL_THRESHOLD", "INVALID_SCORE", null);
    }

    @Test
    void appliesFallbackLimitAndStableIdentityOrderForTiedScores() {
        ChunkSearchService configured = new ChunkSearchService(search, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, true, 0.75, 3));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        var session = configured.answerSearchSession("question");
        List<ChunkSearchHit> raw = List.of(hit("doc-c", "v1", 0, 0.77),
                hit("doc-a", "v1", 0, 0.77), hit("doc-b", "v1", 0, 0.77));

        ChunkSearchService.VectorFallbackResult result = session.vectorFallbackCandidates(raw, true, 2);

        assertThat(result.candidates()).extracting(candidate -> candidate.hit().documentId())
                .containsExactly("doc-a", "doc-b");
        assertThat(result.eligibleFallbackCandidateCount()).isEqualTo(3);
        assertThat(result.candidates()).hasSize(2);
    }

    @Test
    void selectsBoundedReviewCandidatesWithoutChangingFusionAndExcludesNormalReferences() {
        ChunkSearchService configured = new ChunkSearchService(search, embedding,
                MetadataFieldRegistry.defaults(), RagSearchExecutors.directForTests(),
                new VectorRetrievalSettings(0.8, false, 0.75, 3, true, 0.75, 2));
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        var session = configured.answerSearchSession("question");
        ChunkSearchHit high = hit("normal", "v1", 0, 0.8);
        ChunkSearchHit first = hit("doc-b", "v1", 0, 0.79);
        ChunkSearchHit second = hit("doc-a", "v1", 0, 0.78);
        ChunkSearchHit third = hit("doc-c", "v1", 0, 0.77);

        var normal = session.fuse(List.of(), List.of(), List.of(high), 5);
        var result = session.reviewSupplementalCandidates(List.of(first, second, third), true,
                0.75, 2, java.util.Set.of("normal:v1:0"));

        assertThat(normal).containsExactly(high);
        assertThat(result.candidates()).extracting(candidate -> candidate.hit().documentId())
                .containsExactly("doc-b", "doc-a");
        assertThat(result.candidates()).extracting(ChunkSearchService.ReviewSupplementalCandidate::rawScore)
                .containsExactly(0.79, 0.78);
        assertThat(result.eligibleCandidateCount()).isEqualTo(3);
    }

    private ChunkSearchHit hit(String documentId, String ingestionId, int chunkIndex, double score) {
        return new ChunkSearchHit(documentId, ingestionId, documentId + ".txt", "TEXT", chunkIndex,
                "source passage", 0, 15, List.of(), score);
    }

    @Test
    void fusionKeepsDifferentVersionsAndUsesStableTieOrder() {
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        ChunkSearchHit old = new ChunkSearchHit("same", "old", "same.txt", "TEXT",
                0, "old", 0, 3, List.of(), 1.0);
        ChunkSearchHit current = new ChunkSearchHit("same", "current", "same.txt", "TEXT",
                0, "current", 0, 7, List.of(), 1.0);
        var session = service.answerSearchSession("question");

        List<ChunkSearchHit> result = session.fuse(List.of(), List.of(old), List.of(current), 2);

        assertThat(result).containsExactly(current, old);
        assertThat(session.fuse(List.of(), List.of(old), List.of(current), 1)).containsExactly(current);
    }

    @Test
    void failedEmbeddingRetainsGlobalKeywordResults() {
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("model");
        when(embeddingSession.embed("question")).thenThrow(new IllegalStateException("unavailable"));
        ChunkSearchRequest global = new ChunkSearchRequest("question", null, null, 0, 5,
                java.util.Map.of(), List.of("first"), java.util.Map.of("first", "current"));
        ChunkSearchHit found = new ChunkSearchHit("first", "current", "first.txt", "TEXT",
                0, "answer", 0, 6, List.of(), 1.0);
        when(search.search(global)).thenReturn(PagedResult.of(List.of(found), 0, 5, 1));

        var session = service.answerSearchSession("question");
        var globalSearch = session.startGlobal(global);
        List<ChunkSearchHit> keyword = globalSearch.lexical().join();

        assertThat(globalSearch.semantic()).isCompletedExceptionally();
        assertThat(session.fuse(List.of(), keyword, List.of(), 5)).containsExactly(found);
        assertThat(globalSearch.metric(true)).satisfies(metric -> {
            assertThat(metric.status()).isEqualTo("NOT_EXECUTED");
            assertThat(metric.esRequestCount()).isZero();
            assertThat(metric.reason()).isEqualTo("QUERY_EMBEDDING_FAILED");
        });
        assertThat(session.embeddingStatus()).isEqualTo("FAILED");
        assertThat(session.embeddingCallCount()).isEqualTo(1);
        verify(embeddingSession, times(1)).embed("question");
    }

    @Test
    void usesQueryEmbeddingWhenConfigured() {
        ChunkSearchRequest request = new ChunkSearchRequest("question", null, 0, 10);
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("question")).thenReturn(List.of(0.1f, 0.2f));
        when(embeddingSession.modelKey()).thenReturn("CLOUDFLARE:account:model");

        service.search(request);

        verify(search).searchByVector(request, List.of(0.1f, 0.2f), "CLOUDFLARE:account:model");
    }

    @Test
    void keepsKeywordSearchWhenEmbeddingIsUnconfigured() {
        ChunkSearchRequest request = new ChunkSearchRequest("question", null, 0, 10);
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        service.search(request);
        verify(search).search(request);
    }

    @Test
    void mergesKeywordAndVectorHitsWithoutDuplicates() {
        ChunkSearchRequest request = new ChunkSearchRequest("李二龙", null, 0, 3);
        ChunkSearchHit resume = new ChunkSearchHit("resume", "ing", "resume.pdf", "PDF", 0,
                "李二龙的简历", 0, 6, List.of(), 3.0);
        ChunkSearchHit other = new ChunkSearchHit("other", "ing", "other.pdf", "PDF", 0,
                "其他内容", 0, 4, List.of(), 0.8);
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("李二龙")).thenReturn(List.of(0.1f));
        when(embeddingSession.modelKey()).thenReturn("model");
        when(search.search(request)).thenReturn(PagedResult.of(List.of(resume), 0, 3, 1));
        when(search.searchByVector(request, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(other, resume), 0, 3, 2));

        List<ChunkSearchHit> results = service.searchForAnswer(request);

        assertThat(results).containsExactly(resume, other);
    }

    @Test
    void rejectsWeakVectorOnlyCandidatesForAnswers() {
        ChunkSearchRequest request = new ChunkSearchRequest("你好", null, 0, 3);
        ChunkSearchHit unrelated = new ChunkSearchHit("resume", "ing", "resume.pdf", "PDF", 0,
                "李二龙的简历", 0, 6, List.of(), 0.6);
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("你好")).thenReturn(List.of(0.1f));
        when(embeddingSession.modelKey()).thenReturn("model");
        when(search.search(request)).thenReturn(PagedResult.of(List.of(), 0, 3, 0));
        when(search.searchByVector(request, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(unrelated), 0, 3, 1));

        assertThat(service.searchForAnswer(request)).isEmpty();
    }

    @Test
    void reusesOneQueryEmbeddingAcrossDocumentScopes() {
        when(embedding.openSearchSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.embed("question")).thenReturn(List.of(0.1f));
        when(embeddingSession.modelKey()).thenReturn("model");
        ChunkSearchRequest first = new ChunkSearchRequest("question", "first", 0, 3);
        ChunkSearchRequest second = new ChunkSearchRequest("question", "second", 0, 3);
        when(search.search(first)).thenReturn(PagedResult.of(List.of(), 0, 3, 0));
        when(search.search(second)).thenReturn(PagedResult.of(List.of(), 0, 3, 0));
        when(search.searchByVector(first, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(), 0, 3, 0));
        when(search.searchByVector(second, List.of(0.1f), "model"))
                .thenReturn(PagedResult.of(List.of(), 0, 3, 0));

        var session = service.answerSearchSession("question");
        session.search(first);
        session.search(second);

        verify(embeddingSession, times(1)).embed("question");
    }

    @Test
    void runsLexicalSearchWhileQueryEmbeddingIsInFlightAndKeepsScopeOrder() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(2, 8, 1, 8);
        try {
            CountDownLatch embeddingEntered = new CountDownLatch(1);
            CountDownLatch lexicalEntered = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            EmbeddingService.SearchSession session = mock(EmbeddingService.SearchSession.class);
            when(embedding.openSearchSession()).thenReturn(session);
            when(session.configured()).thenReturn(true);
            when(session.modelKey()).thenReturn("model");
            when(session.embed("question")).thenAnswer(invocation -> {
                embeddingEntered.countDown();
                assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(0.1f);
            });
            ChunkSearchRequest first = new ChunkSearchRequest("question", "first", "v1", 0, 2, java.util.Map.of());
            ChunkSearchRequest second = new ChunkSearchRequest("question", "second", "v2", 0, 2, java.util.Map.of());
            when(search.search(any())).thenAnswer(invocation -> {
                lexicalEntered.countDown();
                assertThat(embeddingEntered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
                return PagedResult.of(List.of(), 0, 2, 0);
            });
            when(search.searchByVector(any(), any(), any()))
                    .thenReturn(PagedResult.of(List.of(), 0, 2, 0));

            var sessionSearch = new ChunkSearchService(search, embedding, MetadataFieldRegistry.defaults(), executors)
                    .answerSearchSession("question");
            var resultFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> sessionSearch.searchAll(List.of(first, second)));
            assertThat(embeddingEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(lexicalEntered.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            assertThat(resultFuture.get(2, TimeUnit.SECONDS)).containsExactly(List.of(), List.of());
            verify(search).search(first);
            verify(search).search(second);
            verify(search).searchByVector(first, List.of(0.1f), "model");
            verify(search).searchByVector(second, List.of(0.1f), "model");
        } finally {
            executors.shutdown();
        }
    }

    @Test
    void startsVectorSearchWhenEmbeddingCompletesWithoutWaitingForLexicalSearch() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(2, 8, 1, 8);
        try {
            CountDownLatch lexicalEntered = new CountDownLatch(1);
            CountDownLatch releaseLexical = new CountDownLatch(1);
            CountDownLatch embeddingEntered = new CountDownLatch(1);
            CountDownLatch releaseEmbedding = new CountDownLatch(1);
            CountDownLatch vectorEntered = new CountDownLatch(1);
            CountDownLatch lexicalReturned = new CountDownLatch(1);
            EmbeddingService.SearchSession session = mock(EmbeddingService.SearchSession.class);
            when(embedding.openSearchSession()).thenReturn(session);
            when(session.configured()).thenReturn(true);
            when(session.modelKey()).thenReturn("model");
            when(session.embed("question")).thenAnswer(invocation -> {
                embeddingEntered.countDown();
                assertThat(releaseEmbedding.await(2, TimeUnit.SECONDS)).isTrue();
                return List.of(0.1f);
            });
            ChunkSearchRequest request = new ChunkSearchRequest("question", "doc", "version", 0, 2,
                    java.util.Map.of());
            when(search.search(request)).thenAnswer(invocation -> {
                lexicalEntered.countDown();
                assertThat(releaseLexical.await(2, TimeUnit.SECONDS)).isTrue();
                lexicalReturned.countDown();
                return PagedResult.of(List.of(), 0, 2, 0);
            });
            when(search.searchByVector(request, List.of(0.1f), "model")).thenAnswer(invocation -> {
                vectorEntered.countDown();
                return PagedResult.of(List.of(), 0, 2, 0);
            });

            var searchSession = new ChunkSearchService(search, embedding, MetadataFieldRegistry.defaults(), executors)
                    .answerSearchSession("question");
            var resultFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> searchSession.search(request));
            assertThat(lexicalEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(embeddingEntered.await(2, TimeUnit.SECONDS)).isTrue();
            releaseEmbedding.countDown();
            assertThat(vectorEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(lexicalReturned.getCount()).isEqualTo(1);
            releaseLexical.countDown();
            assertThat(resultFuture.get(2, TimeUnit.SECONDS)).isEmpty();
            verify(search).searchByVector(request, List.of(0.1f), "model");
        } finally {
            executors.shutdown();
        }
    }

    @Test
    void preservesPerDocumentAssociationWhenLexicalQueriesFinishOutOfOrder() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(2, 8, 1, 8);
        try {
            CountDownLatch secondFinished = new CountDownLatch(1);
            EmbeddingService.SearchSession session = mock(EmbeddingService.SearchSession.class);
            when(embedding.openSearchSession()).thenReturn(session);
            when(session.configured()).thenReturn(false);
            ChunkSearchRequest first = new ChunkSearchRequest("question", "doc-a", "version-a", 0, 3,
                    java.util.Map.of("topics", "alpha"));
            ChunkSearchRequest second = new ChunkSearchRequest("question", "doc-b", "version-b", 0, 3,
                    java.util.Map.of("topics", "beta"));
            ChunkSearchHit hitA = new ChunkSearchHit("doc-a", "version-a", "a.txt", "TEXT", 0,
                    "alpha", 0, 5, List.of(), 1.0);
            ChunkSearchHit hitB = new ChunkSearchHit("doc-b", "version-b", "b.txt", "TEXT", 0,
                    "beta", 0, 4, List.of(), 1.0);
            when(search.search(any())).thenAnswer(invocation -> {
                ChunkSearchRequest request = invocation.getArgument(0);
                if ("doc-a".equals(request.documentId())) assertThat(secondFinished.await(2, TimeUnit.SECONDS)).isTrue();
                else secondFinished.countDown();
                return PagedResult.of(List.of("doc-a".equals(request.documentId()) ? hitA : hitB), 0, 3, 1);
            });

            ChunkSearchService service = new ChunkSearchService(search, embedding,
                    MetadataFieldRegistry.defaults(), executors);
            List<List<ChunkSearchHit>> results = service.answerSearchSession("question")
                    .searchAll(List.of(first, second));

            assertThat(results).containsExactly(List.of(hitA), List.of(hitB));
            verify(search).search(first);
            verify(search).search(second);
        } finally {
            executors.shutdown();
        }
    }

    @Test
    void searchExecutorKeepsActiveIoBoundedWhenQueueFallsBackToCaller() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(1, 1, 1, 1);
        try {
            AtomicInteger active = new AtomicInteger();
            AtomicInteger maximumActive = new AtomicInteger();
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            java.util.function.Supplier<Integer> heldTask = () -> {
                int now = active.incrementAndGet();
                maximumActive.accumulateAndGet(now, Math::max);
                try {
                    firstStarted.countDown();
                    assertThat(releaseFirst.await(2, TimeUnit.SECONDS)).isTrue();
                    return now;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                } finally {
                    active.decrementAndGet();
                }
            };
            var first = executors.search(heldTask);
            assertThat(firstStarted.await(2, TimeUnit.SECONDS)).isTrue();
            var second = executors.search(() -> {
                int now = active.incrementAndGet();
                maximumActive.accumulateAndGet(now, Math::max);
                try { return now; } finally { active.decrementAndGet(); }
            });
            CountDownLatch thirdSubmitted = new CountDownLatch(1);
            var thirdSubmission = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                thirdSubmitted.countDown();
                return executors.search(() -> {
                    int now = active.incrementAndGet();
                    maximumActive.accumulateAndGet(now, Math::max);
                    try { return now; } finally { active.decrementAndGet(); }
                });
            });
            assertThat(thirdSubmitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(thirdSubmission.isDone()).isFalse();
            releaseFirst.countDown();
            first.join();
            second.join();
            thirdSubmission.get(2, TimeUnit.SECONDS).join();
            assertThat(maximumActive.get()).isEqualTo(1);
        } finally {
            executors.shutdown();
        }
    }
}
