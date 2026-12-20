package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Validated settings for answer-time vector filtering and bounded low-score recovery. */
@Component
public final class VectorRetrievalSettings {
    public static final int MAX_FALLBACK_TOP_K = 10;
    public static final int MAX_REVIEW_SUPPLEMENTAL_CANDIDATES = 10;

    private final double minimumScore;
    private final boolean fallbackEnabled;
    private final double fallbackMinimumScore;
    private final int fallbackTopK;
    private final boolean reviewSupplementalEnabled;
    private final double reviewSupplementalMinimumScore;
    private final int reviewSupplementalMaximumCandidates;

    public VectorRetrievalSettings(double minimumScore, boolean fallbackEnabled,
            double fallbackMinimumScore, int fallbackTopK) {
        this(minimumScore, fallbackEnabled, fallbackMinimumScore, fallbackTopK, true, 0.75, 3);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public VectorRetrievalSettings(
            @Value("${rag.retrieval.vector.min-score:0.8}") double minimumScore,
            @Value("${rag.retrieval.vector.fallback.enabled:false}") boolean fallbackEnabled,
            @Value("${rag.retrieval.vector.fallback.min-score:0.75}") double fallbackMinimumScore,
            @Value("${rag.retrieval.vector.fallback.top-k:3}") int fallbackTopK,
            @Value("${rag.retrieval.vector.review-supplemental.enabled:true}") boolean reviewSupplementalEnabled,
            @Value("${rag.retrieval.vector.review-supplemental.min-score:0.75}") double reviewSupplementalMinimumScore,
            @Value("${rag.retrieval.vector.review-supplemental.max-candidates:3}")
                    int reviewSupplementalMaximumCandidates) {
        this.minimumScore = requireScore("rag.retrieval.vector.min-score", minimumScore);
        this.fallbackMinimumScore = requireScore(
                "rag.retrieval.vector.fallback.min-score", fallbackMinimumScore);
        if (fallbackMinimumScore > minimumScore)
            throw new IllegalArgumentException(
                    "rag.retrieval.vector.fallback.min-score must not exceed rag.retrieval.vector.min-score");
        if (fallbackTopK < 1 || fallbackTopK > MAX_FALLBACK_TOP_K)
            throw new IllegalArgumentException("rag.retrieval.vector.fallback.top-k must be between 1 and "
                    + MAX_FALLBACK_TOP_K);
        this.reviewSupplementalMinimumScore = requireScore(
                "rag.retrieval.vector.review-supplemental.min-score", reviewSupplementalMinimumScore);
        if (reviewSupplementalMinimumScore > minimumScore)
            throw new IllegalArgumentException("rag.retrieval.vector.review-supplemental.min-score must not exceed "
                    + "rag.retrieval.vector.min-score");
        if (reviewSupplementalMaximumCandidates < 1
                || reviewSupplementalMaximumCandidates > MAX_REVIEW_SUPPLEMENTAL_CANDIDATES)
            throw new IllegalArgumentException("rag.retrieval.vector.review-supplemental.max-candidates must be "
                    + "between 1 and " + MAX_REVIEW_SUPPLEMENTAL_CANDIDATES);
        this.fallbackEnabled = fallbackEnabled;
        this.fallbackTopK = fallbackTopK;
        this.reviewSupplementalEnabled = reviewSupplementalEnabled;
        this.reviewSupplementalMaximumCandidates = reviewSupplementalMaximumCandidates;
    }

    public static VectorRetrievalSettings defaults() {
        return new VectorRetrievalSettings(0.8, false, 0.75, 3, true, 0.75, 3);
    }

    private static double requireScore(String name, double value) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0)
            throw new IllegalArgumentException(name + " must be a finite value between 0.0 and 1.0");
        return value;
    }

    public double minimumScore() { return minimumScore; }
    public boolean fallbackEnabled() { return fallbackEnabled; }
    public double fallbackMinimumScore() { return fallbackMinimumScore; }
    public int fallbackTopK() { return fallbackTopK; }
    public boolean reviewSupplementalEnabled() { return reviewSupplementalEnabled; }
    public double reviewSupplementalMinimumScore() { return reviewSupplementalMinimumScore; }
    public int reviewSupplementalMaximumCandidates() { return reviewSupplementalMaximumCandidates; }
}
