package com.example.raglab.application;

/** Validated routing output used by retrieval and diagnostics. */
public record ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
        java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
        KnowledgeBaseSearchIntent knowledgeBaseSearchIntent, boolean crossDocumentIdentityRequired,
        java.util.List<String> evidenceFacts) {

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
            KnowledgeBaseSearchIntent knowledgeBaseSearchIntent, boolean crossDocumentIdentityRequired) {
        this(route, searchQuery, reason, documentHint, metadataFilters, documentEvidenceRequired,
                knowledgeBaseSearchIntent, crossDocumentIdentityRequired, java.util.List.of());
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint) {
        this(route, searchQuery, reason, documentHint, java.util.Map.of(), false,
                KnowledgeBaseSearchIntent.UNCERTAIN, false);
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters) {
        this(route, searchQuery, reason, documentHint, metadataFilters, false,
                KnowledgeBaseSearchIntent.UNCERTAIN, false);
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired) {
        this(route, searchQuery, reason, documentHint, metadataFilters, documentEvidenceRequired,
                KnowledgeBaseSearchIntent.UNCERTAIN, false);
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
            KnowledgeBaseSearchIntent knowledgeBaseSearchIntent) {
        this(route, searchQuery, reason, documentHint, metadataFilters, documentEvidenceRequired,
                knowledgeBaseSearchIntent, false);
    }

    public ChatRoutingDecision {
        if (route == null) throw new IllegalArgumentException("route is required");
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("routing reason is required");
        reason = reason.trim();
        if (reason.length() > 500) reason = reason.substring(0, 500);
        if (searchQuery != null) {
            searchQuery = searchQuery.trim();
            if (searchQuery.isEmpty()) searchQuery = null;
            else if (searchQuery.length() > 500) searchQuery = searchQuery.substring(0, 500);
        }
        if (documentHint != null) {
            documentHint = documentHint.trim();
            if (documentHint.isEmpty()) documentHint = null;
            else if (documentHint.length() > 200) documentHint = documentHint.substring(0, 200);
        }
        if (route.usesDocuments() && searchQuery == null)
            throw new IllegalArgumentException("document route needs searchQuery");
        metadataFilters = metadataFilters == null ? java.util.Map.of()
                : java.util.Map.copyOf(metadataFilters);
        knowledgeBaseSearchIntent = knowledgeBaseSearchIntent == null
                ? KnowledgeBaseSearchIntent.UNCERTAIN : knowledgeBaseSearchIntent;
        evidenceFacts = evidenceFacts == null ? java.util.List.of() : evidenceFacts.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().limit(8).toList();
    }
}
