package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.raglab.infrastructure.auth.ModelSecretCipher;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ModelSelectionResolverTest {

    private final ModelConnectionStore store = mock(ModelConnectionStore.class);
    private final ModelSecretCipher cipher = mock(ModelSecretCipher.class);
    private final ModelSelectionResolver resolver = new ModelSelectionResolver(store, cipher);

    @Test
    void selectsTheModelBoundToTheRequestedUsage() {
        when(store.findAssignment(ModelPurpose.ROUTING)).thenReturn(Optional.of(new ModelAssignment(
                ModelPurpose.ROUTING, "connection-1", "router-model", Instant.EPOCH)));
        when(store.findConnection("connection-1")).thenReturn(Optional.of(connection(true)));
        when(cipher.decrypt("ciphertext")).thenReturn("secret-key");

        ResolvedModel selected = resolver.resolve(ModelPurpose.ROUTING).orElseThrow();

        assertThat(selected.modelId()).isEqualTo("router-model");
        assertThat(selected.usageType()).isEqualTo(ModelPurpose.ROUTING);
        assertThat(selected.apiKey()).isEqualTo("secret-key");
        assertThat(selected.toString()).doesNotContain("secret-key");
    }

    @Test
    void skipsUnconfiguredOrDisabledUsages() {
        when(store.findAssignment(ModelPurpose.EMBEDDING)).thenReturn(Optional.empty());
        when(store.findAssignment(ModelPurpose.ANSWER)).thenReturn(Optional.of(new ModelAssignment(
                ModelPurpose.ANSWER, "connection-1", "chat-model", Instant.EPOCH)));
        when(store.findConnection("connection-1")).thenReturn(Optional.of(connection(false)));

        assertThat(resolver.resolve(ModelPurpose.EMBEDDING)).isEmpty();
        assertThat(resolver.resolve(ModelPurpose.ANSWER)).isEmpty();
    }

    @Test
    void reportsIndependentEvidenceReviewResolutionAndConfigurationState() {
        when(store.findAssignment(ModelPurpose.EVIDENCE_REVIEW)).thenReturn(Optional.of(new ModelAssignment(
                ModelPurpose.EVIDENCE_REVIEW, "connection-1", "review-model", Instant.EPOCH)));
        when(store.findConnection("connection-1")).thenReturn(Optional.of(connection(true)));
        when(cipher.decrypt("ciphertext")).thenReturn("secret-key");

        ModelResolution resolved = resolver.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW);

        assertThat(resolved.status()).isEqualTo(ModelResolution.Status.RESOLVED);
        assertThat(resolved.model().orElseThrow().usageType()).isEqualTo(ModelPurpose.EVIDENCE_REVIEW);
    }

    @Test
    void distinguishesMissingDisabledAndUnresolvableEvidenceReviewAssignments() {
        when(store.findAssignment(ModelPurpose.EVIDENCE_REVIEW)).thenReturn(Optional.empty(),
                Optional.of(new ModelAssignment(ModelPurpose.EVIDENCE_REVIEW, "connection-1", "review-model",
                        Instant.EPOCH)),
                Optional.of(new ModelAssignment(ModelPurpose.EVIDENCE_REVIEW, "connection-1", "review-model",
                        Instant.EPOCH)));
        when(store.findConnection("connection-1")).thenReturn(Optional.of(connection(false)),
                Optional.of(connection(true)));
        when(cipher.decrypt("ciphertext")).thenThrow(new IllegalStateException("cipher unavailable"));

        assertThat(resolver.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW).status())
                .isEqualTo(ModelResolution.Status.NOT_CONFIGURED);
        assertThat(resolver.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW).status())
                .isEqualTo(ModelResolution.Status.CONNECTION_DISABLED);
        assertThat(resolver.resolveDetailed(ModelPurpose.EVIDENCE_REVIEW).status())
                .isEqualTo(ModelResolution.Status.CONFIGURATION_UNRESOLVABLE);
    }

    private ModelConnection connection(boolean enabled) {
        return new ModelConnection("connection-1", "Main", ModelProvider.OPENAI,
                "ciphertext", enabled, Instant.EPOCH, Instant.EPOCH);
    }
}
