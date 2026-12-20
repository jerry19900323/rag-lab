package com.example.raglab.application;

/** Validated routing output used by retrieval and diagnostics. */
public record ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
        java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
        KnowledgeBaseSearchIntent knowledgeBaseSearchIntent, boolean crossDocumentIdentityRequired,
        java.util.List<String> evidenceFacts, java.util.List<FactRequirement> evidenceRequirements,
        boolean evidencePlanComplete, String evidencePlanStatus, int invalidEvidenceRequirementCount,
        boolean evidenceRequirementsFieldPresent, int rawEvidenceRequirementCount) {

    public record FactRequirement(java.util.List<String> targets, String object, String fact,
            String condition, boolean independentlyVerifiable, String subject, String subjectType,
            String action, String timeScope, String unit, String subjectSource, String factSource,
            String subjectFieldStatus, boolean structureDegraded, String degradationReason) {
        public FactRequirement(java.util.List<String> targets, String object, String fact,
                String condition, boolean independentlyVerifiable) {
            this(targets, object, fact, condition, independentlyVerifiable, "", "UNKNOWN",
                    "", "", "", "UNAVAILABLE", "ROUTING_REQUIREMENT", "NOT_RETURNED", false, "");
        }

        public FactRequirement(java.util.List<String> targets, String object, String fact,
                String condition, boolean independentlyVerifiable, String subject, String subjectType) {
            this(targets, object, fact, condition, independentlyVerifiable, subject, subjectType,
                    "", "", "", subject == null || subject.isBlank() ? "UNAVAILABLE" : "LATEST_USER_MESSAGE",
                    "ROUTING_REQUIREMENT", subject == null || subject.isBlank() ? "EMPTY" : "VALID", false, "");
        }

        public FactRequirement {
            targets = targets == null ? java.util.List.of() : targets.stream()
                    .filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().toList();
            object = object == null ? "" : object.trim();
            fact = fact == null ? "" : fact.trim();
            condition = condition == null ? "" : condition.trim();
            subject = subject == null ? "" : subject.trim();
            subjectType = subjectType == null || subjectType.isBlank()
                    ? "UNKNOWN" : subjectType.trim().toUpperCase(java.util.Locale.ROOT);
            action = clean(action);
            timeScope = clean(timeScope);
            unit = clean(unit);
            subjectSource = clean(subjectSource);
            factSource = clean(factSource);
            subjectFieldStatus = subjectFieldStatus == null || subjectFieldStatus.isBlank()
                    ? "NOT_RETURNED" : subjectFieldStatus.trim().toUpperCase(java.util.Locale.ROOT);
            degradationReason = clean(degradationReason);
        }

        private static String clean(String value) { return value == null ? "" : value.trim(); }
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
            KnowledgeBaseSearchIntent knowledgeBaseSearchIntent, boolean crossDocumentIdentityRequired,
            java.util.List<String> evidenceFacts) {
        this(route, searchQuery, reason, documentHint, metadataFilters, documentEvidenceRequired,
                knowledgeBaseSearchIntent, crossDocumentIdentityRequired, evidenceFacts, java.util.List.of(), false,
                "LEGACY_OR_UNSPECIFIED", 0, false, 0);
    }

    public ChatRoutingDecision(ChatRoute route, String searchQuery, String reason, String documentHint,
            java.util.Map<String, String> metadataFilters, boolean documentEvidenceRequired,
            KnowledgeBaseSearchIntent knowledgeBaseSearchIntent, boolean crossDocumentIdentityRequired,
            java.util.List<String> evidenceFacts, java.util.List<FactRequirement> evidenceRequirements,
            boolean evidencePlanComplete) {
        this(route, searchQuery, reason, documentHint, metadataFilters, documentEvidenceRequired,
                knowledgeBaseSearchIntent, crossDocumentIdentityRequired, evidenceFacts, evidenceRequirements,
                evidencePlanComplete, evidencePlanComplete ? "EXPLICIT_TRUE" : "EXPLICIT_FALSE", 0,
                evidenceRequirements != null && !evidenceRequirements.isEmpty(),
                evidenceRequirements == null ? 0 : evidenceRequirements.size());
    }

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
        java.util.List<String> allFacts = evidenceFacts == null ? java.util.List.of() : evidenceFacts.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().toList();
        java.util.List<FactRequirement> allRequirements = evidenceRequirements == null ? java.util.List.of()
                : evidenceRequirements.stream().filter(java.util.Objects::nonNull)
                        .filter(value -> !value.fact().isBlank()).distinct().toList();
        boolean planTruncated = allFacts.size() > 8 || allRequirements.size() > 8;
        evidenceFacts = allFacts.stream().limit(8).toList();
        evidenceRequirements = allRequirements.stream().limit(8).toList();
        evidencePlanComplete = evidencePlanComplete && !planTruncated;
        evidencePlanStatus = evidencePlanStatus == null || evidencePlanStatus.isBlank()
                ? "UNSPECIFIED" : evidencePlanStatus.trim().toUpperCase(java.util.Locale.ROOT);
        invalidEvidenceRequirementCount = Math.max(0, invalidEvidenceRequirementCount);
        rawEvidenceRequirementCount = Math.max(0, rawEvidenceRequirementCount);
    }
}
