package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Validated settings for answer-time vector filtering and bounded low-score recovery. */
@Component
public final class VectorRetrievalSettings {
    public static final int MAX_FALLBACK_TOP_K = 10;

    private final double minimumScore;
    private final boolean fallbackEnabled;
    private final double fallbackMinimumScore;
    private final int fallbackTopK;

    public VectorRetrievalSettings(
            @Value("${rag.retrieval.vector.min-score:0.8}") double minimumScore,
            @Value("${rag.retrieval.vector.fallback.enabled:false}") boolean fallbackEnabled,
            @Value("${rag.retrieval.vector.fallback.min-score:0.75}") double fallbackMinimumScore,
            @Value("${rag.retrieval.vector.fallback.top-k:3}") int fallbackTopK) {
        this.minimumScore = requireScore("rag.retrieval.vector.min-score", minimumScore);
        this.fallbackMinimumScore = requireScore(
                "rag.retrieval.vector.fallback.min-score", fallbackMinimumScore);
        if (fallbackMinimumScore > minimumScore)
            throw new IllegalArgumentException(
                    "rag.retrieval.vector.fallback.min-score must not exceed rag.retrieval.vector.min-score");
        if (fallbackTopK < 1 || fallbackTopK > MAX_FALLBACK_TOP_K)
            throw new IllegalArgumentException("rag.retrieval.vector.fallback.top-k must be between 1 and "
                    + MAX_FALLBACK_TOP_K);
        this.fallbackEnabled = fallbackEnabled;
        this.fallbackTopK = fallbackTopK;
    }

    public static VectorRetrievalSettings defaults() {
        return new VectorRetrievalSettings(0.8, false, 0.75, 3);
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
}
