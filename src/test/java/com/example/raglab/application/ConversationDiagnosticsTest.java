package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConversationDiagnosticsTest {
    @Test
    void fingerprintsAreStableWithinTheProcessAndSeparateIdentityNamespaces() {
        String user = ConversationDiagnostics.userFingerprint(42L);
        String conversation = ConversationDiagnostics.conversationFingerprint("conversation-id");

        assertThat(ConversationDiagnostics.userFingerprint(42L)).isEqualTo(user);
        assertThat(ConversationDiagnostics.conversationFingerprint("conversation-id")).isEqualTo(conversation);
        assertThat(user).hasSize(16).isNotEqualTo(conversation);
        assertThat(ConversationDiagnostics.userFingerprint(43L)).isNotEqualTo(user);
        assertThat(ConversationDiagnostics.conversationFingerprint("other-id")).isNotEqualTo(conversation);
        assertThat(ConversationDiagnostics.userFingerprint(null)).isNull();
        assertThat(ConversationDiagnostics.conversationFingerprint(null)).isNull();
    }
}
