package com.example.raglab.application;

/** Signals an invalid structured evidence-review response rather than a provider transport failure. */
public final class EvidenceReviewProtocolException extends ChatCompletionException {
    public EvidenceReviewProtocolException(String message) { super(message); }
    public EvidenceReviewProtocolException(String message, Throwable cause) { super(message, cause); }
}
