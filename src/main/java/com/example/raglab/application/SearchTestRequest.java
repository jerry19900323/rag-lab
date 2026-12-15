package com.example.raglab.application;

import java.util.List;

/** One standalone retrieval run without conversation writes or final answer generation. */
public record SearchTestRequest(String question, String knowledgeBaseId, String documentId,
        List<String> documentIds, Integer topK, Boolean assessEvidence) {
    public SearchTestRequest {
        if (question == null || question.isBlank() || question.strip().length() > 2000)
            throw new IllegalArgumentException("question must contain 1 to 2000 characters");
        question = question.strip();
        if (topK != null && (topK < 1 || topK > 10))
            throw new IllegalArgumentException("topK must be between 1 and 10");
        if (assessEvidence == null) assessEvidence = false;
    }
}
