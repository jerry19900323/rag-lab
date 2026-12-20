package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Validated request controls for structured evidence review only. */
@Component
public final class EvidenceReviewSettings {
    private final int minimumOutputTokens;
    private final int applicationMaximumOutputTokens;
    private final int unknownModelOutputTokenCap;
    private final int configuredModelOutputTokenLimit;
    private final int modelContextWindowTokens;
    private final boolean cloudflareThinkingEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public EvidenceReviewSettings(
            @Value("${rag.evidence.review.output.min-tokens:2048}") int minimumOutputTokens,
            @Value("${rag.evidence.review.output.max-tokens:8192}") int applicationMaximumOutputTokens,
            @Value("${rag.evidence.review.output.unknown-model-cap:2048}") int unknownModelOutputTokenCap,
            @Value("${rag.evidence.review.output.model-limit:0}") int configuredModelOutputTokenLimit,
            @Value("${rag.evidence.review.output.context-window:0}") int modelContextWindowTokens,
            @Value("${rag.evidence.review.cloudflare.enable-thinking:false}") boolean cloudflareThinkingEnabled) {
        if (minimumOutputTokens < 1 || applicationMaximumOutputTokens < minimumOutputTokens
                || applicationMaximumOutputTokens > 65536)
            throw new IllegalArgumentException("Evidence review output token bounds are invalid");
        if (unknownModelOutputTokenCap < minimumOutputTokens
                || unknownModelOutputTokenCap > applicationMaximumOutputTokens)
            throw new IllegalArgumentException("Unknown-model output cap must be between the minimum and maximum");
        if (configuredModelOutputTokenLimit < 0 || configuredModelOutputTokenLimit > applicationMaximumOutputTokens)
            throw new IllegalArgumentException("Configured model output limit is outside the application range");
        if (modelContextWindowTokens < 0)
            throw new IllegalArgumentException("Model context window cannot be negative");
        this.minimumOutputTokens = minimumOutputTokens;
        this.applicationMaximumOutputTokens = applicationMaximumOutputTokens;
        this.unknownModelOutputTokenCap = unknownModelOutputTokenCap;
        this.configuredModelOutputTokenLimit = configuredModelOutputTokenLimit;
        this.modelContextWindowTokens = modelContextWindowTokens;
        this.cloudflareThinkingEnabled = cloudflareThinkingEnabled;
    }

    public static EvidenceReviewSettings defaults() {
        return new EvidenceReviewSettings(2048, 8192, 2048, 0, 0, false);
    }

    public int minimumOutputTokens() { return minimumOutputTokens; }
    public int applicationMaximumOutputTokens() { return applicationMaximumOutputTokens; }
    public int unknownModelOutputTokenCap() { return unknownModelOutputTokenCap; }
    public int configuredModelOutputTokenLimit() { return configuredModelOutputTokenLimit; }
    public int modelContextWindowTokens() { return modelContextWindowTokens; }
    public boolean cloudflareThinkingEnabled() { return cloudflareThinkingEnabled; }
}
