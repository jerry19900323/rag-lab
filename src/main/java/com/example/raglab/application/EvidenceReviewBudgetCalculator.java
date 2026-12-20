package com.example.raglab.application;

/** Computes a bounded output allowance for one structured evidence-review request. */
final class EvidenceReviewBudgetCalculator {
    private static final int BASE_TOKENS = 256;
    private static final int PER_NEED_TOKENS = 64;
    private static final int PER_CANDIDATE_TOKENS = 32;
    private static final int PER_RELATION_TOKENS = 40;
    private static final int IDENTITY_TOKENS = 512;
    private static final int MAX_RELATIONS = 512;
    private static final int CONTEXT_MARGIN_MINIMUM = 256;

    record Decision(int requestedOutputTokens, long calculatedOutputTokens,
            Integer estimatedInputTokens, Integer remainingContextTokens,
            Integer effectiveModelOutputLimit, String modelLimitSource, String clampReason,
            String inputEstimateMethod) {}

    private EvidenceReviewBudgetCalculator() {}

    static Decision calculate(EvidenceReviewSettings settings, int candidateCount, int documentCount,
            int needCount, boolean identityRequired, int inputCharacters) {
        if (candidateCount < 0 || documentCount < 0 || needCount < 0 || inputCharacters < 0)
            throw new IllegalArgumentException("Evidence review budget inputs cannot be negative");
        try {
            long relationCount = Math.min(MAX_RELATIONS,
                    Math.multiplyExact((long) candidateCount, (long) needCount));
            long base = Math.addExact(BASE_TOKENS,
                    Math.addExact(Math.multiplyExact(PER_NEED_TOKENS, (long) needCount),
                            Math.addExact(Math.multiplyExact(PER_CANDIDATE_TOKENS, (long) candidateCount),
                                    Math.multiplyExact(PER_RELATION_TOKENS, relationCount))));
            if (identityRequired) base = Math.addExact(base, IDENTITY_TOKENS);
            long demand = divideCeiling(Math.multiplyExact(base, 3L), 2L);
            long target = Math.max(settings.minimumOutputTokens(), demand);
            int appLimit = settings.applicationMaximumOutputTokens();
            int modelLimit = settings.configuredModelOutputTokenLimit() > 0
                    ? settings.configuredModelOutputTokenLimit() : settings.unknownModelOutputTokenCap();
            String modelLimitSource = settings.configuredModelOutputTokenLimit() > 0
                    ? "CONFIGURED_MODEL_LIMIT" : "CONSERVATIVE_UNKNOWN_MODEL_CAP";
            long capped = Math.min(target, Math.min(appLimit, modelLimit));
            Integer estimatedInput = null;
            Integer remainingContext = null;
            if (settings.modelContextWindowTokens() > 0) {
                estimatedInput = estimateInputTokens(inputCharacters);
                int margin = Math.max(CONTEXT_MARGIN_MINIMUM,
                        (int) divideCeiling(settings.modelContextWindowTokens(), 20));
                long remaining = (long) settings.modelContextWindowTokens() - estimatedInput - margin;
                if (remaining < settings.minimumOutputTokens()) {
                    throw new BudgetUnavailableException("INSUFFICIENT_ESTIMATED_CONTEXT", estimatedInput,
                            remaining < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) remaining,
                            modelLimit, modelLimitSource);
                }
                remainingContext = (int) Math.min(Integer.MAX_VALUE, remaining);
                capped = Math.min(capped, remaining);
            }
            if (capped < settings.minimumOutputTokens()) {
                throw new BudgetUnavailableException("MODEL_OUTPUT_CAP_BELOW_MINIMUM", estimatedInput,
                        remainingContext, modelLimit, modelLimitSource);
            }
            String clamp = target > appLimit && appLimit <= modelLimit ? "APPLICATION_MAXIMUM"
                    : target > modelLimit ? modelLimitSource
                    : target > appLimit ? "APPLICATION_MAXIMUM"
                    : remainingContext != null && target > remainingContext ? "REMAINING_CONTEXT"
                    : demand < settings.minimumOutputTokens() ? "MINIMUM_FLOOR" : "NONE";
            int requested = (int) capped;
            return new Decision(requested, demand, estimatedInput, remainingContext, modelLimit,
                    modelLimitSource, clamp, settings.modelContextWindowTokens() > 0
                            ? "UNICODE_CODEPOINTS_WITH_30_PERCENT_MARGIN_NOT_TOKENIZER" : "NOT_ESTIMATED");
        } catch (ArithmeticException exception) {
            throw new BudgetUnavailableException("BUDGET_ARITHMETIC_OVERFLOW", null, null,
                    settings.configuredModelOutputTokenLimit(), "CONFIGURATION_OR_REQUEST_SIZE");
        }
    }

    private static int estimateInputTokens(int inputCharacters) {
        long codePoints = inputCharacters;
        long estimate = divideCeiling(Math.multiplyExact(codePoints, 13L), 10L);
        return (int) Math.min(Integer.MAX_VALUE, estimate);
    }

    private static long divideCeiling(long value, long divisor) {
        return value / divisor + (value % divisor == 0 ? 0 : 1);
    }

    static final class BudgetUnavailableException extends IllegalArgumentException {
        private final String reason;
        private final Integer estimatedInputTokens;
        private final Integer remainingContextTokens;
        private final Integer effectiveModelOutputLimit;
        private final String modelLimitSource;

        BudgetUnavailableException(String reason, Integer estimatedInputTokens, Integer remainingContextTokens,
                Integer effectiveModelOutputLimit, String modelLimitSource) {
            super("Evidence review output budget is unavailable: " + reason);
            this.reason = reason;
            this.estimatedInputTokens = estimatedInputTokens;
            this.remainingContextTokens = remainingContextTokens;
            this.effectiveModelOutputLimit = effectiveModelOutputLimit;
            this.modelLimitSource = modelLimitSource;
        }

        String reason() { return reason; }
        Integer estimatedInputTokens() { return estimatedInputTokens; }
        Integer remainingContextTokens() { return remainingContextTokens; }
        Integer effectiveModelOutputLimit() { return effectiveModelOutputLimit; }
        String modelLimitSource() { return modelLimitSource; }
    }
}
