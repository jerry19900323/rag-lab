package com.example.raglab.application;

import com.example.raglab.infrastructure.auth.ModelSecretCipher;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** Resolves the enabled model selected for a specific application scenario. */
@Service
public class ModelSelectionResolver {

    private final ModelConnectionStore store;
    private final ModelSecretCipher cipher;

    public ModelSelectionResolver(ModelConnectionStore store, ModelSecretCipher cipher) {
        this.store = store;
        this.cipher = cipher;
    }

    public Optional<ResolvedModel> resolve(ModelPurpose usageType) {
        if (usageType == null) throw new IllegalArgumentException("usageType is required");
        return store.findAssignment(usageType)
                .filter(assignment -> assignment.connectionId() != null && assignment.modelId() != null)
                .flatMap(assignment -> store.findConnection(assignment.connectionId())
                        .filter(ModelConnection::enabled)
                        .map(connection -> new ResolvedModel(usageType, connection.provider(),
                                assignment.modelId(), connection.encryptedApiKey() == null
                                        ? null : cipher.decrypt(connection.encryptedApiKey()),
                                connection.accountId(), connection.apiBaseUrl() != null ? connection.apiBaseUrl()
                                        : connection.provider() == ModelProvider.CLOUDFLARE
                                                ? "https://api.cloudflare.com/client/v4/accounts/"
                                                        + connection.accountId() + "/ai/v1"
                                                : null)));
    }

    public ModelResolution resolveDetailed(ModelPurpose usageType) {
        if (usageType == null) {
            throw new IllegalArgumentException("usageType is required");
        }
        try {
            var assignment = store.findAssignment(usageType);
            if (assignment.isEmpty())
                return new ModelResolution(Optional.empty(), ModelResolution.Status.NOT_CONFIGURED);
            if (assignment.get().connectionId() == null || assignment.get().modelId() == null
                    || assignment.get().modelId().isBlank()) {
                return new ModelResolution(Optional.empty(), ModelResolution.Status.CONFIGURATION_UNRESOLVABLE);
            }
            var foundConnection = store.findConnection(assignment.get().connectionId());
            if (foundConnection.isEmpty())
                return new ModelResolution(Optional.empty(), ModelResolution.Status.CONNECTION_UNAVAILABLE);
            ModelConnection connection = foundConnection.get();
            if (!connection.enabled())
                return new ModelResolution(Optional.empty(), ModelResolution.Status.CONNECTION_DISABLED);
            if (!connection.provider().supports(usageType))
                return new ModelResolution(Optional.empty(), ModelResolution.Status.CONFIGURATION_UNRESOLVABLE);
            ResolvedModel resolved = new ResolvedModel(usageType, connection.provider(), assignment.get().modelId(),
                    connection.encryptedApiKey() == null ? null : cipher.decrypt(connection.encryptedApiKey()),
                    connection.accountId(), connection.apiBaseUrl() != null ? connection.apiBaseUrl()
                            : connection.provider() == ModelProvider.CLOUDFLARE
                                    ? "https://api.cloudflare.com/client/v4/accounts/"
                                            + connection.accountId() + "/ai/v1"
                                    : null);
            return new ModelResolution(Optional.of(resolved), ModelResolution.Status.RESOLVED);
        } catch (RuntimeException exception) {
            return new ModelResolution(Optional.empty(), ModelResolution.Status.CONFIGURATION_UNRESOLVABLE);
        }
    }
}
