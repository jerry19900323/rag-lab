package com.example.raglab.application;

import java.util.List;
import java.util.Map;

public record SearchTestResult(String question, String retrievalQuestion, boolean rewritten,
        String knowledgeBaseId, List<String> effectiveDocumentIds, boolean evidenceAssessmentExecuted,
        String evidenceSufficiency, int expansionCount, String outcome,
        List<Map<String, Object>> stages, List<DocumentProfileHit> selectedDocuments,
        List<ChunkSearchService.DocumentRanking> rankings,
        List<ChunkSearchHit> candidates, List<ChunkSearchHit> sources) {}
