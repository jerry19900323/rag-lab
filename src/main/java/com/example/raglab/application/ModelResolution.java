package com.example.raglab.application;

import java.util.Optional;

/** Detailed result for resolving a model purpose without exposing connection credentials. */
public record ModelResolution(Optional<ResolvedModel> model, Status status) {
    public enum Status {
        RESOLVED,
        NOT_CONFIGURED,
        CONNECTION_DISABLED,
        CONNECTION_UNAVAILABLE,
        CONFIGURATION_UNRESOLVABLE
    }

    public ModelResolution {
        model = model == null ? Optional.empty() : model;
    }
}
