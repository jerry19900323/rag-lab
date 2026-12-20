package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ChatModelCallSettingsTest {
    @Test
    void answerOutputBudgetUsesConfigurableDefaultAndCapsExplicitRequests() {
        ChatModelCallSettings defaults = ChatModelCallSettings.defaults();
        assertThat(defaults.answerOutputBudget(null)).isEqualTo(2048);
        assertThat(defaults.answerOutputBudget(512)).isEqualTo(512);
        assertThat(defaults.answerOutputBudget(9000)).isEqualTo(8192);

        ChatModelCallSettings configured = new ChatModelCallSettings("DISABLED", "DISABLED", "DISABLED",
                "DISABLED", "DISABLED", 1024, 2048, 512, 2048, 96, 512, 4096, 192, 3072, 6144);
        assertThat(configured.answerOutputBudget(null)).isEqualTo(3072);
        assertThat(configured.answerOutputBudget(7000)).isEqualTo(6144);
    }

    @Test
    void rejectsInvalidAnswerOutputBounds() {
        assertThatThrownBy(() -> new ChatModelCallSettings("DISABLED", "DISABLED", "DISABLED", "DISABLED",
                "DISABLED", 1024, 2048, 512, 2048, 96, 512, 4096, 192, 128, 8192))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatModelCallSettings("DISABLED", "DISABLED", "DISABLED", "DISABLED",
                "DISABLED", 1024, 2048, 512, 2048, 96, 512, 4096, 192, 4096, 9000))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
