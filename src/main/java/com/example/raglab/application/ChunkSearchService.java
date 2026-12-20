package com.example.raglab.application;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Finds indexed text chunks for retrieval clients. */
@Service
public class ChunkSearchService {
    private final ElasticsearchChunkSearch search;
    private final EmbeddingService embeddingService;
    private final MetadataFieldRegistry metadataFields;
    private final RagSearchExecutors executors;
    private final VectorRetrievalSettings vectorSettings;

    @Autowired
    public ChunkSearchService(ElasticsearchChunkSearch search, EmbeddingService embeddingService,
            MetadataFieldRegistry metadataFields, RagSearchExecutors executors,
            VectorRetrievalSettings vectorSettings) {
        this.search = search;
        this.embeddingService = embeddingService;
        this.metadataFields = metadataFields;
        this.executors = executors;
        this.vectorSettings = vectorSettings;
    }

    public ChunkSearchService(ElasticsearchChunkSearch search, EmbeddingService embeddingService,
            MetadataFieldRegistry metadataFields, RagSearchExecutors executors) {
        this(search, embeddingService, metadataFields, executors, VectorRetrievalSettings.defaults());
    }

    public ChunkSearchService(ElasticsearchChunkSearch search, EmbeddingService embeddingService,
            MetadataFieldRegistry metadataFields) {
        this(search, embeddingService, metadataFields, RagSearchExecutors.directForTests());
    }

    public ChunkSearchService(ElasticsearchChunkSearch search, EmbeddingService embeddingService) {
        this(search, embeddingService, MetadataFieldRegistry.defaults());
    }

    public VectorRetrievalSettings vectorSettings() { return vectorSettings; }

    public java.util.Optional<ChunkSearchHit> findExactChunk(String documentId,String ingestionId,int chunkIndex) {
        if(documentId==null||documentId.isBlank()||ingestionId==null||ingestionId.isBlank()||chunkIndex<0)
            return java.util.Optional.empty();
        return search.findExactChunk(documentId,ingestionId,chunkIndex);
    }

    public PagedResult<ChunkSearchHit> search(ChunkSearchRequest request) {
        if (request == null) throw new IllegalArgumentException("Search parameters are required");
        if (request.scopeIds() != null && request.scopeIds().isEmpty())
            return PagedResult.of(List.of(), request.page(), request.size(), 0);
        if (request.scopeVersions() != null && request.scopeVersions().isEmpty())
            return PagedResult.of(List.of(), request.page(), request.size(), 0);
        ChunkSearchRequest validated = withValidatedFilters(request);
        EmbeddingService.SearchSession session = embeddingService.openSearchSession();
        if (!session.configured()) return search.search(validated);
        return search.searchByVector(validated, session.embed(request.query()), session.modelKey());
    }

    /** Merges lexical and semantic candidates for answer generation using reciprocal rank. */
    public List<ChunkSearchHit> searchForAnswer(ChunkSearchRequest request) {
        return answerSearchSession(request.query()).search(request);
    }

    /** Starts one request-scoped query embedding; later document scopes reuse its exact vector. */
    public AnswerSearchSession answerSearchSession(String query) {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("Search query is required");
        EmbeddingService.SearchSession embedding;
        try {
            embedding = embeddingService.openSearchSession();
        } catch (RuntimeException failure) {
            java.util.concurrent.atomic.AtomicLong completed = new java.util.concurrent.atomic.AtomicLong(
                    System.nanoTime());
            AnswerSearchSession lexicalOnly = new AnswerSearchSession(query, false,
                    CompletableFuture.completedFuture(null), null, completed.get(), completed, completed,
                    new AtomicInteger(), new AtomicInteger());
            lexicalOnly.failures.add("query_embedding_configuration");
            return lexicalOnly;
        }
        long embeddingStarted = System.nanoTime();
        java.util.concurrent.atomic.AtomicLong embeddingTaskStarted = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong embeddingCompleted = new java.util.concurrent.atomic.AtomicLong();
        AtomicInteger embeddingCalls = new AtomicInteger();
        AtomicInteger embeddingDimensions = new AtomicInteger();
        boolean configured = embedding.configured();
        CompletableFuture<List<Float>> vector = configured
                ? executors.embed(() -> {
                    embeddingTaskStarted.set(System.nanoTime());
                    embeddingCalls.incrementAndGet();
                    try {
                        List<Float> values = embedding.embed(query);
                        embeddingDimensions.set(values == null ? 0 : values.size());
                        return values;
                    } finally {
                        embeddingCompleted.set(System.nanoTime());
                    }
                }) : CompletableFuture.completedFuture(null);
        if (!configured) embeddingCompleted.set(System.nanoTime());
        return new AnswerSearchSession(query, configured, vector, embedding.modelKey(), embeddingStarted,
                embeddingTaskStarted, embeddingCompleted, embeddingCalls, embeddingDimensions);
    }

    public final class AnswerSearchSession {
        private final String query;
        private final boolean embeddingConfigured;
        private final CompletableFuture<List<Float>> vector;
        private final String modelKey;
        private final long embeddingStarted;
        private final java.util.concurrent.atomic.AtomicLong embeddingTaskStarted;
        private final java.util.concurrent.atomic.AtomicLong embeddingCompleted;
        private final AtomicInteger embeddingCalls;
        private final AtomicInteger embeddingDimensions;
        private final List<DocumentRanking> rankings = new ArrayList<>();
        private final java.util.Queue<String> failures = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.Queue<ChannelMetric> metrics = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private volatile Map<String, Object> fusionDiagnostics = Map.of();
        private int searchPass;

        private AnswerSearchSession(String query, boolean embeddingConfigured,
                CompletableFuture<List<Float>> vector, String modelKey, long embeddingStarted,
                java.util.concurrent.atomic.AtomicLong embeddingTaskStarted,
                java.util.concurrent.atomic.AtomicLong embeddingCompleted, AtomicInteger embeddingCalls,
                AtomicInteger embeddingDimensions) {
            this.query = query;
            this.embeddingConfigured = embeddingConfigured;
            this.vector = vector;
            this.modelKey = modelKey;
            this.embeddingStarted = embeddingStarted;
            this.embeddingTaskStarted = embeddingTaskStarted;
            this.embeddingCompleted = embeddingCompleted;
            this.embeddingCalls = embeddingCalls;
            this.embeddingDimensions = embeddingDimensions;
        }

        public List<ChunkSearchHit> search(ChunkSearchRequest request) {
            return searchAll(List.of(request)).get(0);
        }

        public GlobalRetrieval startGlobal(ChunkSearchRequest request) {
            if (!query.equals(request.query()) || request.scopeVersions() == null)
                throw new IllegalArgumentException("Global retrieval requires an authorized version scope");
            ChunkSearchRequest validated = withValidatedFilters(request);
            AtomicReference<ChannelMetric> lexicalMetric = new AtomicReference<>(skippedMetric(
                    "global_keyword", null, validated, "EMPTY_AUTHORIZED_SCOPE", false));
            AtomicReference<ChannelMetric> vectorMetric = new AtomicReference<>(skippedMetric(
                    "global_vector", null, validated, embeddingConfigured ? "PENDING_QUERY_EMBEDDING"
                            : "NOT_CONFIGURED", true));
            if (validated.scopeVersions().isEmpty())
                return new GlobalRetrieval(CompletableFuture.completedFuture(List.of()),
                        CompletableFuture.completedFuture(List.of()), false, System.nanoTime(),
                        new java.util.concurrent.atomic.AtomicLong(), new java.util.concurrent.atomic.AtomicLong(),
                        lexicalMetric, vectorMetric, validated);
            long started = System.nanoTime();
            java.util.concurrent.atomic.AtomicLong lexicalCompleted = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicLong vectorCompleted = new java.util.concurrent.atomic.AtomicLong();
            CompletableFuture<List<ChunkSearchHit>> lexical = executors.search(() -> {
                long taskStarted = System.nanoTime();
                try {
                    PagedResult<ChunkSearchHit> page = search.search(validated);
                    lexicalMetric.set(completedMetric("global_keyword", null, validated, page,
                            elapsedMs(taskStarted), false));
                    return page.items();
                } catch (RuntimeException failure) {
                    lexicalMetric.set(failedMetric("global_keyword", null, validated, failure,
                            elapsedMs(taskStarted), false));
                    throw failure;
                }
            });
            lexical.whenComplete((ignored, failure) -> lexicalCompleted.set(System.nanoTime()));
            CompletableFuture<List<ChunkSearchHit>> semantic = embeddingConfigured
                    ? vector.thenCompose(values -> executors.search(() -> {
                        long taskStarted = System.nanoTime();
                        try {
                            PagedResult<ChunkSearchHit> page = search.searchByVector(validated, values, modelKey);
                            vectorMetric.set(completedMetric("global_vector", null, validated, page,
                                    elapsedMs(taskStarted), true));
                            return page.items();
                        } catch (RuntimeException failure) {
                            vectorMetric.set(failedMetric("global_vector", null, validated, failure,
                                    elapsedMs(taskStarted), true));
                            throw failure;
                        }
                    }))
                    : CompletableFuture.completedFuture(List.of());
            if (!embeddingConfigured) vectorMetric.set(skippedMetric("global_vector", null, validated,
                    "NOT_CONFIGURED", true));
            else semantic.whenComplete((ignored, failure) -> {
                if (failure != null && "PENDING_QUERY_EMBEDDING".equals(vectorMetric.get().reason()))
                    vectorMetric.set(skippedMetric("global_vector", null, validated,
                            "QUERY_EMBEDDING_FAILED", true));
            });
            semantic.whenComplete((ignored, failure) -> vectorCompleted.set(System.nanoTime()));
            return new GlobalRetrieval(lexical, semantic, embeddingConfigured, started,
                    lexicalCompleted, vectorCompleted, lexicalMetric, vectorMetric, validated);
        }

        public boolean embeddingFailed() { return vector.isCompletedExceptionally(); }
        public long embeddingDurationMs() {
            long completed = embeddingCompleted.get();
            return completed == 0 ? -1 : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    completed - embeddingStarted);
        }
        public long embeddingTaskDurationMs() {
            long started = embeddingTaskStarted.get();
            long completed = embeddingCompleted.get();
            return started == 0 || completed == 0 ? -1 : elapsedBetween(started, completed);
        }
        public long embeddingQueueWaitMs() {
            long started = embeddingTaskStarted.get();
            return started == 0 ? -1 : elapsedBetween(embeddingStarted, started);
        }
        public int embeddingCallCount() { return embeddingCalls.get(); }
        public int embeddingDimensions() { return embeddingDimensions.get(); }
        public long startedNanos() { return embeddingStarted; }
        public String embeddingModelId() {
            return modelKey == null ? null : modelKey.substring(modelKey.lastIndexOf(':') + 1);
        }
        public String embeddingProvider() {
            return modelKey == null || !modelKey.contains(":") ? null : modelKey.substring(0, modelKey.indexOf(':'));
        }
        public String embeddingFailureType() { return failureType(vector); }
        public String embeddingStatus() {
            if (!embeddingConfigured) return "NOT_CONFIGURED";
            if (!vector.isDone()) return "PENDING";
            return vector.isCompletedExceptionally() ? "FAILED" : "SUCCESS";
        }
        public Map<String, Object> fusionDiagnostics() { return fusionDiagnostics; }
        public boolean embeddingConfigured() { return embeddingConfigured; }
        public VectorRetrievalSettings vectorSettings() { return vectorSettings; }

        /** Returns bounded low-score candidates from successful vector channels already executed this request. */
        public VectorFallbackResult vectorFallbackCandidates(List<ChunkSearchHit> globalVector,
                boolean globalVectorCompleted, int maximumCandidates) {
            if (maximumCandidates < 1)
                return new VectorFallbackResult(0, 0, 0, 0, 0, List.of(), List.of());
            Map<String, MutableVectorFallbackCandidate> unique = new LinkedHashMap<>();
            int rawCount = 0;
            if (globalVectorCompleted && globalVector != null) {
                for (int index = 0; index < globalVector.size(); index++) {
                    addFallbackCandidate(unique, globalVector.get(index), "global_vector", index + 1);
                    rawCount++;
                }
            }
            Set<String> successfulScopedDocuments = metrics.stream()
                    .filter(metric -> "scoped_vector".equals(metric.channel())
                            && "COMPLETED".equals(metric.status()))
                    .map(ChannelMetric::documentId).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toSet());
            for (DocumentRanking ranking : rankings) {
                if (!successfulScopedDocuments.contains(ranking.documentId())) continue;
                for (RankedChunk item : ranking.vector()) {
                    addFallbackCandidate(unique, item.hit(), "scoped_vector", item.rank());
                    rawCount++;
                }
            }
            List<VectorFallbackCandidate> all = unique.values().stream()
                    .map(MutableVectorFallbackCandidate::freeze)
                    .sorted(Comparator.comparingDouble(VectorFallbackCandidate::rawScore).reversed()
                            .thenComparing(candidate -> stableHitKey(candidate.hit())))
                    .toList();
            List<VectorFallbackCandidate> eligible = all.stream()
                    .filter(VectorFallbackCandidate::eligible).toList();
            List<VectorFallbackCandidate> selected = eligible.stream().limit(Math.min(maximumCandidates,
                    VectorRetrievalSettings.MAX_FALLBACK_TOP_K)).toList();
            return new VectorFallbackResult(rawCount, all.size(), eligible.size(),
                    (int) all.stream().filter(candidate -> Double.isFinite(candidate.rawScore())
                            && candidate.rawScore() >= vectorSettings.minimumScore()).count(),
                    (int) all.stream().filter(candidate -> !Double.isFinite(candidate.rawScore())).count(),
                    selected, all.stream().limit(50).toList());
        }

        /** Returns bounded below-threshold vector hits for the REVIEWED decision only. */
        public ReviewSupplementalResult reviewSupplementalCandidates(List<ChunkSearchHit> globalVector,
                boolean globalVectorCompleted, double minimumScore, int maximumCandidates,
                Set<String> excludedReferences) {
            if (maximumCandidates < 1 || !Double.isFinite(minimumScore))
                return new ReviewSupplementalResult(0, 0, 0, 0, List.of());
            Map<String, MutableReviewSupplementalCandidate> unique = new LinkedHashMap<>();
            int rawCount = 0;
            int invalidSourceCount = 0;
            if (globalVectorCompleted && globalVector != null) {
                for (int index = 0; index < globalVector.size(); index++) {
                    ChunkSearchHit hit = globalVector.get(index);
                    rawCount++;
                    if (!validReviewSource(hit)) {
                        invalidSourceCount++;
                        continue;
                    }
                    addReviewCandidate(unique, hit, "global_vector", index + 1);
                }
            }
            Set<String> successfulScopedDocuments = metrics.stream()
                    .filter(metric -> "scoped_vector".equals(metric.channel())
                            && "COMPLETED".equals(metric.status()))
                    .map(ChannelMetric::documentId).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toSet());
            for (DocumentRanking ranking : rankings) {
                if (!successfulScopedDocuments.contains(ranking.documentId())) continue;
                for (RankedChunk item : ranking.vector()) {
                    rawCount++;
                    ChunkSearchHit hit = item.hit();
                    if (!validReviewSource(hit)) {
                        invalidSourceCount++;
                        continue;
                    }
                    addReviewCandidate(unique, hit, "scoped_vector", item.rank());
                }
            }
            List<ReviewSupplementalCandidate> eligible = unique.values().stream()
                    .map(MutableReviewSupplementalCandidate::freeze)
                    .filter(candidate -> !excludedReferences.contains(stableHitKey(candidate.hit())))
                    .filter(candidate -> Double.isFinite(candidate.rawScore())
                            && candidate.rawScore() >= minimumScore
                            && candidate.rawScore() < vectorSettings.minimumScore())
                    .sorted(Comparator.comparingDouble(ReviewSupplementalCandidate::rawScore).reversed()
                            .thenComparing(candidate -> stableHitKey(candidate.hit())))
                    .toList();
            List<ReviewSupplementalCandidate> selected = eligible.stream()
                    .limit(Math.min(maximumCandidates,
                            VectorRetrievalSettings.MAX_REVIEW_SUPPLEMENTAL_CANDIDATES)).toList();
            return new ReviewSupplementalResult(rawCount, unique.size(), eligible.size(), invalidSourceCount,
                    selected);
        }

        private boolean validReviewSource(ChunkSearchHit hit) {
            return hit != null && hit.documentId() != null && !hit.documentId().isBlank()
                    && hit.ingestionId() != null && !hit.ingestionId().isBlank()
                    && hit.chunkIndex() >= 0 && hit.content() != null && !hit.content().isBlank();
        }

        private void addReviewCandidate(Map<String, MutableReviewSupplementalCandidate> unique,
                ChunkSearchHit hit, String channel, int rank) {
            unique.computeIfAbsent(stableHitKey(hit), ignored -> new MutableReviewSupplementalCandidate(hit, rank))
                    .add(hit, channel, rank);
        }

        private final class MutableReviewSupplementalCandidate {
            private ChunkSearchHit hit;
            private double score;
            private int rank;
            private final Map<String, Integer> ranks = new LinkedHashMap<>();

            private MutableReviewSupplementalCandidate(ChunkSearchHit hit, int rank) {
                this.hit = hit;
                this.score = hit.score();
                this.rank = rank;
            }

            private void add(ChunkSearchHit candidate, String channel, int candidateRank) {
                ranks.merge(channel, candidateRank, Math::min);
                if (Double.compare(candidate.score(), score) > 0) {
                    hit = candidate;
                    score = candidate.score();
                    rank = candidateRank;
                }
            }

            private ReviewSupplementalCandidate freeze() {
                return new ReviewSupplementalCandidate(hit, score, rank, Map.copyOf(ranks));
            }
        }

        private void addFallbackCandidate(Map<String, MutableVectorFallbackCandidate> unique,
                ChunkSearchHit hit, String channel, int rank) {
            String key = stableHitKey(hit);
            MutableVectorFallbackCandidate candidate = unique.computeIfAbsent(key,
                    ignored -> new MutableVectorFallbackCandidate(hit, rank));
            candidate.add(hit, channel, rank);
        }

        private final class MutableVectorFallbackCandidate {
            private ChunkSearchHit hit;
            private double rawScore;
            private int rank;
            private final Map<String, Integer> channelRanks = new LinkedHashMap<>();

            private MutableVectorFallbackCandidate(ChunkSearchHit hit, int rank) {
                this.hit = hit;
                this.rawScore = hit.score();
                this.rank = rank;
            }

            private void add(ChunkSearchHit candidate, String channel, int candidateRank) {
                channelRanks.merge(channel, candidateRank, Math::min);
                if (Double.compare(candidate.score(), rawScore) > 0) {
                    hit = candidate;
                    rawScore = candidate.score();
                    rank = candidateRank;
                }
            }

            private VectorFallbackCandidate freeze() {
                boolean valid = Double.isFinite(rawScore);
                boolean eligible = valid && rawScore >= vectorSettings.fallbackMinimumScore()
                        && rawScore < vectorSettings.minimumScore();
                String reason = !valid ? "INVALID_SCORE"
                        : rawScore >= vectorSettings.minimumScore() ? "AT_OR_ABOVE_NORMAL_THRESHOLD"
                        : rawScore < vectorSettings.fallbackMinimumScore() ? "BELOW_FALLBACK_THRESHOLD" : null;
                return new VectorFallbackCandidate(hit, rawScore, rank, Map.copyOf(channelRanks), eligible, reason);
            }
        }

        public List<ChunkSearchHit> fuse(List<ChunkSearchHit> scoped,
                List<ChunkSearchHit> globalLexical, List<ChunkSearchHit> globalVector, int limit) {
            Map<String, ChunkSearchHit> hits = new LinkedHashMap<>();
            Map<String, Integer> lexicalRanks = new LinkedHashMap<>();
            Map<String, Integer> vectorRanks = new LinkedHashMap<>();
            for (DocumentRanking ranking : rankings) {
                addBestRanks(ranking.lexical(), hits, lexicalRanks);
                addBestRanks(ranking.vector().stream().filter(RankedChunk::includedInFusion).toList(),
                        hits, vectorRanks);
            }
            addBestRanks(ranked(globalLexical, "LEXICAL_SCORE", null, false), hits, lexicalRanks);
            addBestRanks(ranked(globalVector, "VECTOR_SCORE", null, true).stream()
                    .filter(RankedChunk::includedInFusion).toList(), hits, vectorRanks);
            for (ChunkSearchHit hit : scoped) hits.putIfAbsent(hitKey(hit), hit);
            List<Map.Entry<String, ChunkSearchHit>> ordered = hits.entrySet().stream().sorted((left, right) -> {
                int score = Double.compare(fusionScore(right.getKey(), lexicalRanks, vectorRanks),
                        fusionScore(left.getKey(), lexicalRanks, vectorRanks));
                return score != 0 ? score : left.getKey().compareTo(right.getKey());
            }).limit(limit).toList();
            List<ChunkSearchHit> selected = ordered.stream().map(Map.Entry::getValue).toList();
            try {
                fusionDiagnostics = buildFusionDiagnostics(rankings, globalLexical, globalVector,
                        lexicalRanks, vectorRanks, hits, selected, limit);
            } catch (RuntimeException diagnosticFailure) {
                fusionDiagnostics = Map.of("status", "FAILED",
                        "reason", diagnosticFailure.getClass().getSimpleName());
            }
            return selected;
        }

        private void addBestRanks(List<RankedChunk> ranked, Map<String, ChunkSearchHit> hits,
                Map<String, Integer> ranks) {
            for (RankedChunk item : ranked) {
                String key = hitKey(item.hit());
                hits.putIfAbsent(key, item.hit());
                ranks.merge(key, item.rank(), Math::min);
            }
        }

        private double fusionScore(String key, Map<String, Integer> lexical, Map<String, Integer> vector) {
            return (lexical.containsKey(key) ? 1.0 / (60 + lexical.get(key)) : 0)
                    + (vector.containsKey(key) ? 1.0 / (60 + vector.get(key)) : 0);
        }

        public List<DocumentRanking> rankings() { return List.copyOf(rankings); }
        public List<String> failures() { return List.copyOf(failures); }
        public List<ChannelMetric> metrics() { return List.copyOf(metrics); }

        /**
         * Starts independent lexical searches alongside the shared query embedding; vector searches
         * start as soon as that embedding is ready. Result lists stay in request order regardless
         * of subtask completion order.
         */
        public List<List<ChunkSearchHit>> searchAll(List<ChunkSearchRequest> requests) {
            if (requests == null || requests.isEmpty()) return List.of();
            int pass = ++searchPass;
            List<ChunkSearchRequest> validated = requests.stream().map(request -> {
                if (request == null || !query.equals(request.query()))
                    throw new IllegalArgumentException("Search query differs from the prepared query");
                return withValidatedFilters(request);
            }).toList();

            List<CompletableFuture<PagedResult<ChunkSearchHit>>> lexicalFutures = new ArrayList<>(validated.size());
            CompletableFuture<List<PagedResult<ChunkSearchHit>>> vectorPagesFuture = null;
            try {
                for (ChunkSearchRequest request : validated) {
                    CompletableFuture<PagedResult<ChunkSearchHit>> lexical = executors.search(() -> {
                        long started = System.nanoTime();
                        try {
                            PagedResult<ChunkSearchHit> page = search.search(request);
                            metrics.add(completedMetric("scoped_keyword", request.documentId(), request,
                                    page, elapsedMs(started), false));
                            return page;
                        } catch (RuntimeException failure) {
                            metrics.add(failedMetric("scoped_keyword", request.documentId(), request,
                                    failure, elapsedMs(started), false));
                            throw failure;
                        }
                    });
                    lexicalFutures.add(lexical
                            .exceptionally(failure -> {
                                failures.add("scoped_keyword:" + request.documentId());
                                if (metrics.stream().noneMatch(metric -> metric.channel().equals("scoped_keyword")
                                        && request.documentId().equals(metric.documentId())))
                                    metrics.add(skippedMetric("scoped_keyword", request.documentId(), request,
                                            "TASK_REJECTED", false));
                                return PagedResult.of(List.of(), request.page(), request.size(), 0);
                            }));
                }
                if (!embeddingConfigured) {
                    for (ChunkSearchRequest request : validated)
                        metrics.add(skippedMetric("scoped_vector", request.documentId(), request,
                                "NOT_CONFIGURED", true));
                    List<PagedResult<ChunkSearchHit>> lexicalPages = await(lexicalFutures);
                    for (int i = 0; i < validated.size(); i++) {
                        List<ChunkSearchHit> hits = lexicalPages.get(i).items();
                        rankings.add(new DocumentRanking(pass, validated.get(i).documentId(),
                                ranked(hits, "LEXICAL_SCORE", null, false), List.of(),
                                ranked(hits, "LEXICAL_SCORE", null, false), "NOT_EXECUTED", "NOT_EXECUTED"));
                    }
                    return lexicalPages.stream().map(PagedResult::items).toList();
                }

                // Submit vector requests as soon as the one shared query embedding is ready. Do not
                // make them wait for every independent lexical request to finish.
                vectorPagesFuture = vector.thenCompose(queryVector -> {
                    List<CompletableFuture<PagedResult<ChunkSearchHit>>> vectorFutures = new ArrayList<>(
                            validated.size());
                    for (ChunkSearchRequest request : validated) {
                        CompletableFuture<PagedResult<ChunkSearchHit>> semantic = executors.search(() -> {
                            long started = System.nanoTime();
                            try {
                                PagedResult<ChunkSearchHit> page = search.searchByVector(request, queryVector,
                                        modelKey);
                                metrics.add(completedMetric("scoped_vector", request.documentId(), request,
                                        page, elapsedMs(started), true));
                                return page;
                            } catch (RuntimeException failure) {
                                metrics.add(failedMetric("scoped_vector", request.documentId(), request,
                                        failure, elapsedMs(started), true));
                                throw failure;
                            }
                        });
                        vectorFutures.add(semantic
                                .exceptionally(failure -> {
                                    failures.add("scoped_vector:" + request.documentId());
                                    if (metrics.stream().noneMatch(metric -> metric.channel().equals("scoped_vector")
                                            && request.documentId().equals(metric.documentId())))
                                        metrics.add(skippedMetric("scoped_vector", request.documentId(), request,
                                                "TASK_REJECTED", true));
                                    return PagedResult.of(List.of(), request.page(), request.size(), 0);
                                }));
                    }
                    return CompletableFuture.allOf(vectorFutures.toArray(CompletableFuture[]::new))
                            .thenApply(ignored -> vectorFutures.stream().map(ChunkSearchService.this::await).toList());
                }).exceptionally(failure -> {
                    failures.add("query_embedding");
                    for (ChunkSearchRequest request : validated)
                        metrics.add(skippedMetric("scoped_vector", request.documentId(), request,
                                "QUERY_EMBEDDING_FAILED", true));
                    return validated.stream()
                            .map(request -> PagedResult.<ChunkSearchHit>of(List.of(), request.page(), request.size(), 0))
                            .toList();
                });
                List<PagedResult<ChunkSearchHit>> lexicalPages = await(lexicalFutures);
                List<PagedResult<ChunkSearchHit>> vectorPages = await(vectorPagesFuture);
                List<List<ChunkSearchHit>> merged = new ArrayList<>(validated.size());
                for (int i = 0; i < validated.size(); i++) {
                    ChunkSearchRequest request = validated.get(i);
                    List<ChunkSearchHit> vectorRaw = vectorPages.get(i).items();
                    List<ChunkSearchHit> semantic = vectorRaw.stream()
                            .filter(hit -> hit.score() >= vectorSettings.minimumScore()).toList();
                    List<ChunkSearchHit> lexical = lexicalPages.get(i).items();
                    List<ChunkSearchHit> fused = mergeForAnswer(request, lexical, semantic);
                    rankings.add(new DocumentRanking(pass, request.documentId(),
                            ranked(lexical, "LEXICAL_SCORE", null, false),
                            ranked(vectorRaw, "VECTOR_SCORE", null, true),
                            ranked(fused, "RRF_SCORE", rrfScores(lexical, semantic), false),
                            "EXECUTED", "EXECUTED"));
                    merged.add(fused);
                }
                return List.copyOf(merged);
            } catch (RuntimeException failure) {
                lexicalFutures.forEach(future -> future.cancel(true));
                if (vectorPagesFuture != null) vectorPagesFuture.cancel(true);
                vector.cancel(true);
                throw failure;
            }
        }
    }

    public record GlobalRetrieval(CompletableFuture<List<ChunkSearchHit>> lexical,
            CompletableFuture<List<ChunkSearchHit>> semantic, boolean vectorConfigured,
            long startedNanos, java.util.concurrent.atomic.AtomicLong lexicalCompletedNanos,
            java.util.concurrent.atomic.AtomicLong vectorCompletedNanos,
            AtomicReference<ChannelMetric> lexicalMetricReference,
            AtomicReference<ChannelMetric> vectorMetricReference, ChunkSearchRequest request) {
        public GlobalRetrieval(CompletableFuture<List<ChunkSearchHit>> lexical,
                CompletableFuture<List<ChunkSearchHit>> semantic, boolean vectorConfigured,
                long startedNanos, java.util.concurrent.atomic.AtomicLong lexicalCompletedNanos,
                java.util.concurrent.atomic.AtomicLong vectorCompletedNanos) {
            this(lexical, semantic, vectorConfigured, startedNanos, lexicalCompletedNanos,
                    vectorCompletedNanos, new AtomicReference<>(), new AtomicReference<>(), null);
        }
        public long durationMs(boolean vector) {
            long completed = vector ? vectorCompletedNanos.get() : lexicalCompletedNanos.get();
            return completed == 0 ? -1 : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    completed - startedNanos);
        }
        public ChannelMetric metric(boolean vector) {
            return (vector ? vectorMetricReference : lexicalMetricReference).get();
        }
        public void cancel() {
            lexical.cancel(true);
            semantic.cancel(true);
        }
    }
    public record ChannelMetric(String channel, String documentId, String documentVersion, String status,
            int count, int distinctCount, long durationMs, int esRequestCount, int requestSize, Long totalHits,
            String totalHitsRelation, Integer k, Integer numCandidates, String reason,
            Map<String, String> authorizedVersions, int authorizedScopeCount) {
        public ChannelMetric(String channel, String documentId, String status, int count, long durationMs) {
            this(channel, documentId, null, status, count, count, durationMs, 0, 0, null, null,
                    null, null, null, Map.of(), 0);
        }
    }

    public record RankedChunk(ChunkSearchHit hit, int rank, double score, String scoreType,
            boolean includedInFusion) {}
    public record DocumentRanking(int pass, String documentId, List<RankedChunk> lexical,
            List<RankedChunk> vector, List<RankedChunk> fused,
            String vectorStatus, String fusionStatus) {}
    public record VectorFallbackCandidate(ChunkSearchHit hit, double rawScore, int rank,
            Map<String, Integer> channelRanks, boolean eligible, String reason) {}
    public record VectorFallbackResult(int rawCandidateCount, int uniqueVectorCandidateCount,
            int eligibleFallbackCandidateCount, int atOrAboveNormalThresholdCount, int invalidScoreCount,
            List<VectorFallbackCandidate> candidates, List<VectorFallbackCandidate> diagnostics) {}
    public record ReviewSupplementalCandidate(ChunkSearchHit hit, double rawScore, int rank,
            Map<String, Integer> channelRanks) {}
    public record ReviewSupplementalResult(int rawCandidateCount, int uniqueVectorCandidateCount,
            int eligibleCandidateCount, int invalidSourceCount,
            List<ReviewSupplementalCandidate> candidates) {}

    private static ChannelMetric completedMetric(String channel, String documentId, ChunkSearchRequest request,
            PagedResult<ChunkSearchHit> page, long durationMs, boolean vector) {
        int k = vector ? (request.page() + 1) * request.size() : 0;
        int candidates = vector ? Math.min(10_000, Math.max(100, k * 2)) : 0;
        Long totalHits = page.totalHitsRelation() == null
                || page.totalHitsRelation().equalsIgnoreCase("UNKNOWN") ? null : page.totalElements();
        return new ChannelMetric(channel, documentId, request.documentVersion(), "COMPLETED",
                page.items().size(), (int) page.items().stream().map(ChunkSearchService::stableHitKey)
                        .distinct().count(), durationMs, 1, request.size(), totalHits,
                page.totalHitsRelation(), vector ? k : null, vector ? candidates : null, null,
                boundedVersions(request.scopeVersions()), scopeVersionCount(request.scopeVersions()));
    }

    private static ChannelMetric failedMetric(String channel, String documentId, ChunkSearchRequest request,
            RuntimeException failure, long durationMs, boolean vector) {
        int k = vector ? (request.page() + 1) * request.size() : 0;
        return new ChannelMetric(channel, documentId, request.documentVersion(), "FAILED", 0, 0,
                durationMs, 1, request.size(), null, null, vector ? k : null,
                vector ? Math.min(10_000, Math.max(100, k * 2)) : null,
                failure.getClass().getSimpleName(), boundedVersions(request.scopeVersions()),
                scopeVersionCount(request.scopeVersions()));
    }

    private static ChannelMetric skippedMetric(String channel, String documentId, ChunkSearchRequest request,
            String reason, boolean vector) {
        return new ChannelMetric(channel, documentId, request.documentVersion(),
                "NOT_EXECUTED", 0, 0, -1, 0, 0, null, null,
                null, null, reason,
                boundedVersions(request.scopeVersions()), scopeVersionCount(request.scopeVersions()));
    }

    private static Map<String, String> boundedVersions(Map<String, String> versions) {
        if (versions == null || versions.isEmpty()) return Map.of();
        Map<String, String> bounded = new LinkedHashMap<>();
        versions.entrySet().stream().limit(50).forEach(entry -> bounded.put(entry.getKey(), entry.getValue()));
        return java.util.Collections.unmodifiableMap(bounded);
    }

    private static int scopeVersionCount(Map<String, String> versions) {
        return versions == null ? 0 : versions.size();
    }

    private static String stableHitKey(ChunkSearchHit hit) {
        return hit.documentId() + ":" + hit.ingestionId() + ":" + hit.chunkIndex();
    }

    private static long elapsedMs(long startedNanos) {
        return elapsedBetween(startedNanos, System.nanoTime());
    }

    private static long elapsedBetween(long startedNanos, long completedNanos) {
        return Math.max(0, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(completedNanos - startedNanos));
    }

    private static String failureType(CompletableFuture<?> future) {
        if (!future.isCompletedExceptionally()) return null;
        try {
            future.join();
            return null;
        } catch (CompletionException failure) {
            Throwable cause = failure;
            while (cause.getCause() != null) cause = cause.getCause();
            return cause.getClass().getSimpleName();
        }
    }

    private Map<String, Object> buildFusionDiagnostics(List<DocumentRanking> documentRankings,
            List<ChunkSearchHit> globalLexical, List<ChunkSearchHit> globalVector,
            Map<String, Integer> lexicalRanks, Map<String, Integer> vectorRanks,
            Map<String, ChunkSearchHit> hits, List<ChunkSearchHit> selected, int limit) {
        Map<String, Integer> globalKeywordRanks = ranks(globalLexical);
        Map<String, Integer> globalVectorRanks = ranks(globalVector);
        Map<String, Integer> scopedKeywordRanks = new LinkedHashMap<>();
        Map<String, Integer> scopedVectorRanks = new LinkedHashMap<>();
        Map<String, Double> keywordRaw = new LinkedHashMap<>();
        Map<String, Double> vectorRaw = new LinkedHashMap<>();
        for (DocumentRanking ranking : documentRankings) {
            mergeBest(scopedKeywordRanks, ranking.lexical());
            mergeBest(scopedVectorRanks, ranking.vector());
            ranking.lexical().forEach(item -> keywordRaw.putIfAbsent(hitKey(item.hit()), item.hit().score()));
            ranking.vector().forEach(item -> vectorRaw.putIfAbsent(hitKey(item.hit()), item.hit().score()));
        }
        globalLexical.forEach(hit -> keywordRaw.putIfAbsent(hitKey(hit), hit.score()));
        globalVector.forEach(hit -> vectorRaw.putIfAbsent(hitKey(hit), hit.score()));

        Set<String> keywordKeys = new LinkedHashSet<>(lexicalRanks.keySet());
        Set<String> vectorKeys = new LinkedHashSet<>(vectorRanks.keySet());
        Set<String> both = new LinkedHashSet<>(keywordKeys);
        both.retainAll(vectorKeys);
        List<String> keywordOnly = keywordKeys.stream().filter(key -> !vectorKeys.contains(key)).toList();
        List<String> vectorOnly = vectorKeys.stream().filter(key -> !keywordKeys.contains(key)).toList();
        Set<String> selectedKeys = selected.stream().map(this::hitKey)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> keywordBaseline = keywordKeys.stream().sorted(Comparator
                .comparingDouble((String key) -> 1.0 / (60 + lexicalRanks.get(key))).reversed()
                .thenComparing(Comparator.naturalOrder())).limit(limit).toList();
        Set<String> keywordBaselineSet = Set.copyOf(keywordBaseline);
        Set<String> sharedTopK = new LinkedHashSet<>(keywordBaselineSet);
        sharedTopK.retainAll(selectedKeys);
        long rankChanged = sharedTopK.stream().filter(key ->
                keywordBaseline.indexOf(key) != selected.stream().map(this::hitKey).toList().indexOf(key)).count();
        List<Double> rawVectorScores = new ArrayList<>(vectorRaw.values());
        Set<String> rawVectorKeys = new LinkedHashSet<>(vectorRaw.keySet());
        List<ChunkSearchHit> allRanked = hits.entrySet().stream().sorted((left, right) -> {
            int score = Double.compare(rrfScore(right.getKey(), lexicalRanks, vectorRanks),
                    rrfScore(left.getKey(), lexicalRanks, vectorRanks));
            return score != 0 ? score : left.getKey().compareTo(right.getKey());
        }).map(Map.Entry::getValue).toList();
        List<Map<String, Object>> candidateRows = new ArrayList<>();
        int finalRank = 0;
        for (ChunkSearchHit hit : allRanked) {
            String key = hitKey(hit);
            finalRank++;
            candidateRows.add(candidateRow(hit, key, globalKeywordRanks, globalVectorRanks,
                    scopedKeywordRanks, scopedVectorRanks, lexicalRanks, vectorRanks,
                    keywordRaw, vectorRaw, finalRank, selectedKeys.contains(key)));
        }
        int rowLimit = 100;
        List<Map<String, Object>> boundedRows = candidateRows.stream().limit(rowLimit).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rrfConstant", 60);
        result.put("keywordWeight", 1.0);
        result.put("vectorWeight", 1.0);
        result.put("finalLimit", limit);
        result.put("globalKeywordCount", globalLexical.size());
        result.put("globalVectorRawCount", globalVector.size());
        result.put("scopedKeywordCount", documentRankings.stream().mapToInt(r -> r.lexical().size()).sum());
        result.put("scopedVectorRawCount", documentRankings.stream().mapToInt(r -> r.vector().size()).sum());
        result.put("keywordEffectiveCount", keywordKeys.size());
        result.put("vectorEffectiveCount", vectorKeys.size());
        result.put("keywordOnlyCount", keywordOnly.size());
        result.put("vectorOnlyCount", vectorOnly.size());
        result.put("bothCount", both.size());
        result.put("fusedCandidateCount", hits.size());
        result.put("selectedCount", selected.size());
        result.put("selectedKeywordOnlyCount", selected.stream().map(this::hitKey)
                .filter(key -> keywordKeys.contains(key) && !vectorKeys.contains(key)).count());
        result.put("selectedVectorOnlyCount", selected.stream().map(this::hitKey)
                .filter(key -> vectorKeys.contains(key) && !keywordKeys.contains(key)).count());
        result.put("selectedBothCount", selected.stream().map(this::hitKey)
                .filter(both::contains).count());
        result.put("keywordBaselineTopK", keywordBaseline.size());
        result.put("keywordBaselineScope", "CURRENT_RETRIEVED_CANDIDATE_SET_ONLY");
        result.put("mixedTopK", selected.size());
        result.put("topKIntersection", sharedTopK.size());
        result.put("mixedAddedCount", selectedKeys.stream().filter(key -> !keywordBaselineSet.contains(key)).count());
        result.put("keywordRemovedCount", keywordBaselineSet.stream().filter(key -> !selectedKeys.contains(key)).count());
        result.put("topKRankChangedCount", rankChanged);
        result.put("vectorChangedTopK", !keywordBaselineSet.equals(selectedKeys) || rankChanged > 0);
        result.put("vectorThreshold", vectorSettings.minimumScore());
        result.put("vectorThresholdScoreType", "RAW_ES_SCORE_USED_BY_BUSINESS_FILTER");
        result.put("vectorThresholdStage", "BEFORE_RRF_INPUT");
        result.put("vectorScoreConversion", "NONE_IN_APPLICATION_LAYER");
        result.put("vectorRawCountBeforeThreshold", rawVectorScores.size());
        result.put("vectorUniqueCountAfterThreshold", vectorKeys.size());
        result.put("vectorUniqueCountBeforeThreshold", rawVectorKeys.size());
        result.put("vectorUniqueThresholdFilteredCount", rawVectorKeys.stream()
                .filter(key -> !vectorKeys.contains(key)).count());
        result.put("vectorThresholdFilteredCount", documentRankings.stream()
                .flatMap(r -> r.vector().stream()).filter(item -> !item.includedInFusion()).count()
                + globalVector.stream().filter(hit -> hit.score() < vectorSettings.minimumScore()).count());
        result.put("vectorRawScoreStats", scoreStats(rawVectorScores));
        result.put("vectorEffectiveScoreStats", scoreStats(vectorKeys.stream()
                .map(vectorRaw::get).filter(java.util.Objects::nonNull).toList()));
        result.put("candidateDetails", boundedRows);
        result.put("candidateDetailsTruncated", candidateRows.size() > rowLimit);
        return java.util.Collections.unmodifiableMap(result);
    }

    private Map<String, Object> scoreStats(List<Double> values) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("count", values.size());
        if (!values.isEmpty()) {
            stats.put("min", values.stream().mapToDouble(Double::doubleValue).min().orElse(0));
            stats.put("max", values.stream().mapToDouble(Double::doubleValue).max().orElse(0));
            stats.put("average", values.stream().mapToDouble(Double::doubleValue).average().orElse(0));
        }
        return stats;
    }

    private Map<String, Object> candidateRow(ChunkSearchHit hit, String key,
            Map<String, Integer> globalKeywordRanks, Map<String, Integer> globalVectorRanks,
            Map<String, Integer> scopedKeywordRanks, Map<String, Integer> scopedVectorRanks,
            Map<String, Integer> effectiveKeywordRanks, Map<String, Integer> effectiveVectorRanks,
            Map<String, Double> keywordRaw, Map<String, Double> vectorRaw, int finalRank, boolean selected) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("documentId", hit.documentId());
        row.put("ingestionId", hit.ingestionId());
        row.put("chunkIndex", hit.chunkIndex());
        row.put("fileName", hit.fileName());
        row.put("globalKeywordRank", globalKeywordRanks.get(key));
        row.put("globalVectorRank", globalVectorRanks.get(key));
        row.put("scopedKeywordRank", scopedKeywordRanks.get(key));
        row.put("scopedVectorRank", scopedVectorRanks.get(key));
        row.put("effectiveKeywordRank", effectiveKeywordRanks.get(key));
        row.put("effectiveVectorRank", effectiveVectorRanks.get(key));
        row.put("keywordRawScore", keywordRaw.get(key));
        row.put("vectorRawScore", vectorRaw.get(key));
        row.put("vectorSimilarity", null);
        row.put("keywordRrfContribution", contribution(effectiveKeywordRanks.get(key)));
        row.put("vectorRrfContribution", contribution(effectiveVectorRanks.get(key)));
        row.put("rrfScore", rrfScore(key, effectiveKeywordRanks, effectiveVectorRanks));
        row.put("finalRank", finalRank);
        row.put("selected", selected);
        return row;
    }

    private Map<String, Integer> ranks(List<ChunkSearchHit> candidates) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (int i = 0; i < candidates.size(); i++) result.putIfAbsent(hitKey(candidates.get(i)), i + 1);
        return result;
    }

    private void mergeBest(Map<String, Integer> destination, List<RankedChunk> source) {
        source.forEach(item -> destination.merge(hitKey(item.hit()), item.rank(), Math::min));
    }

    private double contribution(Integer rank) {
        return rank == null ? 0 : 1.0 / (60 + rank);
    }

    private double rrfScore(String key, Map<String, Integer> lexical, Map<String, Integer> vector) {
        return contribution(lexical.get(key)) + contribution(vector.get(key));
    }

    private List<RankedChunk> ranked(List<ChunkSearchHit> hits, String scoreType,
            Map<String, Double> rrfScores, boolean vectorThresholdApplies) {
        List<RankedChunk> result = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            ChunkSearchHit hit = hits.get(i);
            result.add(new RankedChunk(hit, i + 1,
                    rrfScores == null ? hit.score() : rrfScores.getOrDefault(hitKey(hit), 0.0), scoreType,
                    !vectorThresholdApplies || hit.score() >= vectorSettings.minimumScore()));
        }
        return List.copyOf(result);
    }

    private Map<String, Double> rrfScores(List<ChunkSearchHit> lexical, List<ChunkSearchHit> semantic) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (int i = 0; i < lexical.size(); i++) scores.merge(hitKey(lexical.get(i)), 1.0 / (61 + i), Double::sum);
        for (int i = 0; i < semantic.size(); i++) scores.merge(hitKey(semantic.get(i)), 1.0 / (61 + i), Double::sum);
        return scores;
    }

    private String hitKey(ChunkSearchHit hit) {
        return hit.documentId() + ":" + hit.ingestionId() + ":" + hit.chunkIndex();
    }

    private ChunkSearchRequest withValidatedFilters(ChunkSearchRequest request) {
        return new ChunkSearchRequest(request.query(), request.documentId(), request.documentVersion(),
                request.page(), request.size(), metadataFields.validateFilters(request.metadataFilters()),
                request.scopeIds(), request.scopeVersions());
    }

    private List<ChunkSearchHit> mergeForAnswer(ChunkSearchRequest request,
            List<ChunkSearchHit> lexical, List<ChunkSearchHit> semantic) {
        Map<String, ChunkSearchHit> hits = new LinkedHashMap<>();
        Map<String, Double> ranks = new LinkedHashMap<>();
        addRanks(lexical, hits, ranks);
        addRanks(semantic, hits, ranks);
        return hits.entrySet().stream()
                .sorted((left, right) -> Double.compare(ranks.get(right.getKey()), ranks.get(left.getKey())))
                .limit(request.size()).map(Map.Entry::getValue).toList();
    }

    private void addRanks(List<ChunkSearchHit> candidates, Map<String, ChunkSearchHit> hits,
            Map<String, Double> ranks) {
        for (int index = 0; index < candidates.size(); index++) {
            ChunkSearchHit hit = candidates.get(index);
            String key = hit.documentId() + ":" + hit.ingestionId() + ":" + hit.chunkIndex();
            hits.putIfAbsent(key, hit);
            ranks.merge(key, 1.0 / (60 + index + 1), Double::sum);
        }
    }

    private <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw exception;
        }
    }

    private <T> List<T> await(List<CompletableFuture<T>> futures) {
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get();
            return futures.stream().map(this::await).toList();
        } catch (InterruptedException exception) {
            futures.forEach(future -> future.cancel(true));
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("Chunk retrieval was interrupted");
        } catch (java.util.concurrent.ExecutionException exception) {
            futures.forEach(future -> future.cancel(true));
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new CompletionException(cause);
        } catch (RuntimeException failure) {
            futures.forEach(future -> future.cancel(true));
            throw failure;
        }
    }
}
