package com.example.raglab.application;

import java.util.Locale;

/** Selects how retrieved document passages are prepared for the answer model. */
public enum EvidenceProcessingMode {
    REVIEWED,
    DIRECT;

    public static EvidenceProcessingMode parse(String value) {
        if (value == null || value.isBlank()) return REVIEWED;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "Invalid rag.evidence.mode value '" + value + "'; allowed values are REVIEWED and DIRECT",
                    exception);
        }
    }
}
