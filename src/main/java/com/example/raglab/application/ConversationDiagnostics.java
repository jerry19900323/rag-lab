package com.example.raglab.application;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Creates process-local, keyed fingerprints for conversation diagnostics. */
public final class ConversationDiagnostics {
    private static final byte[] KEY = new byte[32];

    static {
        new SecureRandom().nextBytes(KEY);
    }

    private ConversationDiagnostics() {}

    public static String fingerprint(String namespace, String value) {
        if (value == null) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
            byte[] digest = mac.doFinal((namespace + ":" + value).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Conversation diagnostic fingerprint is unavailable", exception);
        }
    }

    public static String userFingerprint(Long userId) {
        return userId == null ? null : fingerprint("user", Long.toString(userId));
    }

    public static String conversationFingerprint(String conversationId) {
        return conversationId == null ? null : fingerprint("conversation", conversationId);
    }
}
