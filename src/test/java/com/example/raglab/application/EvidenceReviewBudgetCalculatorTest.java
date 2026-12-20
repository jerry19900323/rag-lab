package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EvidenceReviewBudgetCalculatorTest {
    private EvidenceReviewSettings defaults = EvidenceReviewSettings.defaults();
    private EvidenceReviewSettings knownLimit(int max, int context) {
        return new EvidenceReviewSettings(2048, 8192, 2048, max, context, false);
    }

    @Test
    void oneNeedOneCandidateUsesConfiguredMinimum() {
        var decision = calculate(defaults, 1, 1, 1, false, 1000);
        assertThat(decision.requestedOutputTokens()).isEqualTo(2048);
        assertThat(decision.clampReason()).isEqualTo("MINIMUM_FLOOR");
    }

    @Test
    void threeSupplementalCandidatesRemainWithinMinimumBudget() {
        var decision = calculate(defaults, 3, 3, 1, false, 1500);
        assertThat(decision.requestedOutputTokens()).isEqualTo(2048);
    }

    @Test
    void tenCandidatesGrowBudgetWhenConfiguredModelLimitIsKnown() {
        var decision = calculate(knownLimit(8192, 0), 10, 6, 2, false, 4000);
        assertThat(decision.requestedOutputTokens()).isGreaterThan(2048);
    }

    @Test
    void multipleNeedsAndCandidateRelationsGrowBudget() {
        var decision = calculate(knownLimit(8192, 0), 10, 8, 10, false, 8000);
        assertThat(decision.requestedOutputTokens()).isGreaterThan(4096);
        assertThat(decision.requestedOutputTokens()).isLessThanOrEqualTo(8192);
    }

    @Test
    void crossDocumentIdentityReservesAdditionalBudget() {
        var ordinary = calculate(knownLimit(8192, 0), 3, 3, 2, false, 3000);
        var identity = calculate(knownLimit(8192, 0), 3, 3, 2, true, 3000);
        assertThat(identity.calculatedOutputTokens()).isGreaterThan(ordinary.calculatedOutputTokens());
    }

    @Test
    void applicationMaximumClampsLargeReviews() {
        var decision = calculate(knownLimit(8192, 0), 100, 100, 100, true, 10000);
        assertThat(decision.requestedOutputTokens()).isEqualTo(8192);
        assertThat(decision.clampReason()).isEqualTo("APPLICATION_MAXIMUM");
    }

    @Test
    void configuredModelOutputLimitClampsApplicationBudget() {
        var decision = calculate(knownLimit(3072, 0), 100, 100, 100, true, 10000);
        assertThat(decision.requestedOutputTokens()).isEqualTo(3072);
        assertThat(decision.clampReason()).isEqualTo("CONFIGURED_MODEL_LIMIT");
    }

    @Test
    void unknownModelUsesConservativeConfiguredCap() {
        var decision = calculate(defaults, 100, 100, 100, true, 10000);
        assertThat(decision.requestedOutputTokens()).isEqualTo(2048);
        assertThat(decision.modelLimitSource()).isEqualTo("CONSERVATIVE_UNKNOWN_MODEL_CAP");
    }

    @Test
    void contextEstimateLimitsOutputAndIsExplicitlyHeuristic() {
        var decision = calculate(knownLimit(8192, 20000), 10, 5, 3, false, 10000);
        assertThat(decision.estimatedInputTokens()).isEqualTo(13000);
        assertThat(decision.remainingContextTokens()).isLessThan(20000);
        assertThat(decision.inputEstimateMethod()).contains("NOT_TOKENIZER");
    }

    @Test
    void insufficientEstimatedContextFailsBeforeRequest() {
        assertThatThrownBy(() -> calculate(knownLimit(8192, 4000), 3, 3, 2, false, 3000))
                .isInstanceOf(EvidenceReviewBudgetCalculator.BudgetUnavailableException.class)
                .hasMessageContaining("INSUFFICIENT_ESTIMATED_CONTEXT");
    }

    @Test
    void belowMinimumModelOutputCapabilityFailsClosed() {
        var settings = new EvidenceReviewSettings(2048, 8192, 2048, 1024, 0, false);
        assertThatThrownBy(() -> calculate(settings, 1, 1, 1, false, 100))
                .isInstanceOf(EvidenceReviewBudgetCalculator.BudgetUnavailableException.class)
                .hasMessageContaining("MODEL_OUTPUT_CAP_BELOW_MINIMUM");
    }

    @Test
    void extremeInputsRemainBoundedWithoutIntegerOverflow() {
        var decision = calculate(knownLimit(8192, 0), Integer.MAX_VALUE, 1,
                Integer.MAX_VALUE, true, Integer.MAX_VALUE);
        assertThat(decision.requestedOutputTokens()).isEqualTo(8192);
    }

    private static EvidenceReviewBudgetCalculator.Decision calculate(EvidenceReviewSettings settings,
            int candidates, int documents, int needs, boolean identity, int inputChars) {
        return EvidenceReviewBudgetCalculator.calculate(settings, candidates, documents, needs, identity, inputChars);
    }
}
