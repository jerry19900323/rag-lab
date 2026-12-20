package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class VectorRetrievalSettingsTest {

    @Test
    void defaultsPreserveNormalThresholdAndDisableRecovery() {
        VectorRetrievalSettings settings = VectorRetrievalSettings.defaults();

        assertThat(settings.minimumScore()).isEqualTo(0.8);
        assertThat(settings.fallbackEnabled()).isFalse();
        assertThat(settings.fallbackMinimumScore()).isEqualTo(0.75);
        assertThat(settings.fallbackTopK()).isEqualTo(3);
        assertThat(settings.reviewSupplementalEnabled()).isTrue();
        assertThat(settings.reviewSupplementalMinimumScore()).isEqualTo(0.75);
        assertThat(settings.reviewSupplementalMaximumCandidates()).isEqualTo(3);
    }

    @Test
    void rejectsNonFiniteAndOutOfRangeThresholds() {
        assertThatThrownBy(() -> new VectorRetrievalSettings(Double.NaN, false, 0.75, 3))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("finite");
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, false, Double.POSITIVE_INFINITY, 3))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("finite");
        assertThatThrownBy(() -> new VectorRetrievalSettings(1.01, false, 0.75, 3))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 0.0 and 1.0");
    }

    @Test
    void rejectsFallbackThresholdAboveNormalThreshold() {
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, true, 0.81, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not exceed");
    }

    @Test
    void rejectsFallbackTopKOutsideSafeRange() {
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, true, 0.75, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 1 and 10");
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, true, 0.75, 11))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 1 and 10");
    }

    @Test
    void rejectsInvalidReviewSupplementalSettings() {
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, false, 0.75, 3,
                true, Double.NaN, 3)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, false, 0.75, 3,
                true, 0.81, 3)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not exceed");
        assertThatThrownBy(() -> new VectorRetrievalSettings(0.8, false, 0.75, 3,
                true, 0.75, 11)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 1 and 10");
    }
}
