package com.example.raglab.application;

import java.time.Instant;

public record KnowledgeBase(String knowledgeBaseId, String name, Instant createdAt,
        Instant updatedAt, String description, boolean companyReadable, boolean legacyReviewRequired,
        java.util.List<String> readDepartmentIds, java.util.List<String> maintainDepartmentIds) {
    public KnowledgeBase(String knowledgeBaseId, String name, Instant createdAt) {
        this(knowledgeBaseId, name, createdAt, createdAt, "", false, false,
                java.util.List.of(), java.util.List.of());
    }
}
