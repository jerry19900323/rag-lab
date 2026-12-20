package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EvidenceProcessingModeTest {
    @Test
    void defaultsToReviewedWhenConfigurationIsMissing() {
        assertThat(EvidenceProcessingMode.parse(null)).isEqualTo(EvidenceProcessingMode.REVIEWED);
        assertThat(EvidenceProcessingMode.parse(" ")).isEqualTo(EvidenceProcessingMode.REVIEWED);
    }

    @Test
    void parsesDirectModeWithoutCaseSensitivity() {
        assertThat(EvidenceProcessingMode.parse("direct")).isEqualTo(EvidenceProcessingMode.DIRECT);
    }

    @Test
    void rejectsInvalidModeWithThePropertyNameAndAllowedValues() {
        assertThatThrownBy(() -> EvidenceProcessingMode.parse("BYPASS"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rag.evidence.mode")
                .hasMessageContaining("REVIEWED and DIRECT");
    }
}
