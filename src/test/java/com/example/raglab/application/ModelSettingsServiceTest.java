package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.infrastructure.auth.ModelSecretCipher;
import com.example.raglab.infrastructure.web.ModelCatalogClient;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import static org.mockito.Mockito.doThrow;

class ModelSettingsServiceTest {

    private final ModelConnectionStore store = mock(ModelConnectionStore.class);
    private final ModelSecretCipher cipher = mock(ModelSecretCipher.class);
    private final ModelCatalogClient catalog = mock(ModelCatalogClient.class);
    private final ModelSettingsService service = new ModelSettingsService(store, cipher, catalog);

    @Test
    void createsConnectionAndReturnsApiKeyForEdit() {
        when(cipher.encrypt("secret-key")).thenReturn("encrypted-value");

        ModelConnectionView view = service.create(new ModelConnectionInput(
                " Main ", ModelProvider.OPENAI, "secret-key", true));

        ArgumentCaptor<ModelConnection> saved = ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).saveConnection(saved.capture());
        assertThat(saved.getValue().encryptedApiKey()).isEqualTo("encrypted-value");
        assertThat(view.name()).isEqualTo("Main");
        assertThat(view.hasApiKey()).isTrue();
        assertThat(view.apiKey()).isEqualTo("secret-key");
        assertThat(view.toString()).doesNotContain("secret-key").doesNotContain("encrypted-value");
    }

    @Test
    void listsConnectionWithDecryptedApiKeyForEdit() {
        when(store.listConnections()).thenReturn(List.of(connection(ModelProvider.OPENAI, true)));
        when(cipher.decrypt("ciphertext")).thenReturn("secret-key");

        ModelConnectionView edit = service.connections().get(0);

        assertThat(edit.apiKey()).isEqualTo("secret-key");
        assertThat(edit.hasApiKey()).isTrue();
        assertThat(edit.toString()).doesNotContain("secret-key");
        verify(cipher).decrypt("ciphertext");
    }

    @Test
    void savesAccountAndApiAddressForModelCatalog() {
        when(cipher.encrypt("secret-key")).thenReturn("encrypted-value");
        ModelConnectionView view = service.create(new ModelConnectionInput(
                "Main", ModelProvider.OPENAI, "secret-key", true,
                " account-123 ", "https://example.com/v1/"));

        ArgumentCaptor<ModelConnection> saved = ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).saveConnection(saved.capture());
        assertThat(saved.getValue().accountId()).isEqualTo("account-123");
        assertThat(saved.getValue().apiBaseUrl()).isEqualTo("https://example.com/v1");
        assertThat(view.apiBaseUrl()).isEqualTo("https://example.com/v1");
        assertThat(view.toString()).doesNotContain("secret-key").doesNotContain("encrypted-value");
    }

    @Test
    void rejectsInvalidApiAddress() {
        assertThatThrownBy(() -> service.create(new ModelConnectionInput(
                "Main", ModelProvider.OLLAMA, null, true, null, "file:///etc/passwd")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void updatesConnectionWithoutReplacingStoredKeyWhenKeyOmitted() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));
        when(cipher.decrypt("ciphertext")).thenReturn("secret-key");

        ModelConnectionView view = service.update("id", new ModelConnectionInput(
                "Renamed", ModelProvider.OPENAI, null, false));

        ArgumentCaptor<ModelConnection> saved = ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).saveConnection(saved.capture());
        assertThat(saved.getValue().encryptedApiKey()).isEqualTo("ciphertext");
        assertThat(view.enabled()).isFalse();
        assertThat(view.apiKey()).isEqualTo("secret-key");
    }

    @Test
    void discoversModelsUsingDecryptedCredential() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));
        when(cipher.decrypt("ciphertext")).thenReturn("secret-key");
        when(catalog.listModels(ModelProvider.OPENAI, "secret-key", null, null))
                .thenReturn(List.of(new ModelOption("model-1", "Model 1")));

        assertThat(service.test("id").discoveredModelCount()).isEqualTo(1);
        verify(catalog).listModels(ModelProvider.OPENAI, "secret-key", null, null);

    }

    @Test
    void cloudflareRequiresAccountId() {
        assertThatThrownBy(() -> service.create(new ModelConnectionInput(
                "Workers AI", ModelProvider.CLOUDFLARE, "token", true, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("accountId");
    }

    @Test
    void createsCloudflareConnectionAndModelAssignmentTogether() {
        when(cipher.encrypt("token")).thenReturn("encrypted-token");

        ModelConnectionView view = service.create(new ModelConnectionInput(
                "Workers AI", ModelProvider.CLOUDFLARE, "token", true,
                "account-123", null, ModelPurpose.ANSWER, "@cf/meta/llama-3.1-8b-instruct"));

        ArgumentCaptor<ModelAssignment> saved = ArgumentCaptor.forClass(ModelAssignment.class);
        verify(store).saveAssignment(saved.capture());
        assertThat(saved.getValue().purpose()).isEqualTo(ModelPurpose.ANSWER);
        assertThat(saved.getValue().connectionId()).isEqualTo(view.connectionId());
        assertThat(saved.getValue().modelId()).isEqualTo("@cf/meta/llama-3.1-8b-instruct");
    }

    @Test
    void rejectsCloudflareConnectionWithoutModelId() {
        assertThatThrownBy(() -> service.create(new ModelConnectionInput(
                "Workers AI", ModelProvider.CLOUDFLARE, "token", true,
                "account-123", null, ModelPurpose.ANSWER, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("modelId");
    }

    @Test
    void startsWithAllPurposesUnassigned() {
        assertThat(service.assignments()).extracting(ModelAssignment::connectionId)
                .hasSize(ModelPurpose.values().length)
                .containsOnlyNulls();
    }

    @Test
    void listsUsageTypesForTheAddModelForm() {
        assertThat(service.usageTypes()).extracting(ModelUsageTypeView::usageType)
                .contains(ModelPurpose.ANSWER, ModelPurpose.EMBEDDING, ModelPurpose.ROUTING,
                        ModelPurpose.EVIDENCE_REVIEW);
    }

    @Test
    void selectsOneModelForOneUsage() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));

        ModelAssignment saved = service.assign(ModelPurpose.ROUTING,
                new ModelAssignmentInput("id", "router-model"));

        assertThat(saved.purpose()).isEqualTo(ModelPurpose.ROUTING);
        assertThat(saved.modelId()).isEqualTo("router-model");
        verify(store).saveAssignment(saved);
    }

    @Test
    void evidenceReviewPurposeCanBeAssignedThroughGenericSettings() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));

        ModelAssignment saved = service.assign(ModelPurpose.EVIDENCE_REVIEW,
                new ModelAssignmentInput("id", "review-model"));

        assertThat(saved.purpose()).isEqualTo(ModelPurpose.EVIDENCE_REVIEW);
        assertThat(saved.modelId()).isEqualTo("review-model");
        verify(store).saveAssignment(saved);
        assertThat(ModelProvider.OPENAI.supportedPurposes()).contains(ModelPurpose.EVIDENCE_REVIEW);
    }

    @Test
    void rejectsEmbeddingAssignmentForChatOnlyProvider() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.DEEPSEEK, true)));

        assertThatThrownBy(() -> service.assign(ModelPurpose.EMBEDDING,
                new ModelAssignmentInput("id", "deepseek-flash")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not support");
    }

    @Test
    void permitsDisablingOnePurposeWithoutAConnection() {
        ModelAssignment assignment = service.assign(ModelPurpose.ROUTING, new ModelAssignmentInput(null, null));

        assertThat(assignment.connectionId()).isNull();
        verify(store).saveAssignment(any(ModelAssignment.class));
    }

    @Test
    void removesExistingConnection() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));

        service.delete("id");

        verify(store).deleteConnection("id");
    }

    @Test
    void reportsFailedConnectionDeletion() {
        when(store.findConnection("id")).thenReturn(Optional.of(connection(ModelProvider.OPENAI, true)));
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(store).deleteConnection("id");

        assertThatThrownBy(() -> service.delete("id"))
                .isInstanceOf(ModelConnectionDeleteException.class);
    }

    private ModelConnection connection(ModelProvider provider, boolean enabled) {
        return new ModelConnection("id", "Main", provider, "ciphertext", enabled, Instant.EPOCH, Instant.EPOCH);
    }
}
