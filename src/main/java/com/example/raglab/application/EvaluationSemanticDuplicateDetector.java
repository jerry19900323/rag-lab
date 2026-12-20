package com.example.raglab.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Produces semantic duplicate-risk signals without deleting or merging evaluation cases. */
final class EvaluationSemanticDuplicateDetector {
    private EvaluationSemanticDuplicateDetector() {}

    interface Vectorizer {
        String modelKey();
        List<Float> embed(String text);
    }

    record Candidate(String type, String id, String text) {}
    record Detection(String status, String riskLevel, String matchedType, String matchedId,
            Double cosineSimilarity, String method, String modelKey, String reason, int embeddingCalls) {}

    static final class Session {
        private final Vectorizer vectorizer;
        private final double threshold;
        private final int maximumCalls;
        private final int maximumCharacters;
        private final Map<String, List<Float>> vectors = new LinkedHashMap<>();
        private final java.util.Set<String> failedVectors = new java.util.HashSet<>();
        private final List<Candidate> candidates = new ArrayList<>();
        private int calls;
        private String corpusIncompleteReason;

        Session(Vectorizer vectorizer, double threshold, int maximumCalls) {
            this(vectorizer, threshold, maximumCalls, 12000);
        }

        Session(Vectorizer vectorizer, double threshold, int maximumCalls, int maximumCharacters) {
            this.vectorizer = vectorizer;
            this.threshold = threshold;
            this.maximumCalls = maximumCalls;
            this.maximumCharacters = maximumCharacters;
        }

        void add(Candidate candidate) {
            if (candidate != null && candidate.text() != null && !candidate.text().isBlank()) candidates.add(candidate);
        }
        void markCorpusIncomplete(String reason) { corpusIncompleteReason = reason; }

        Detection check(String text) {
            int startedCalls = calls;
            if (vectorizer == null) return result("NOT_EXECUTED", "UNKNOWN", null, null, null,
                    "NONE", "MODEL_NOT_CONFIGURED", startedCalls);
            if (text == null || normalize(text).length() > maximumCharacters) return result("NOT_EXECUTED", "UNKNOWN",
                    null, null, null, "COSINE", "TEXT_EXCEEDS_CONFIGURED_LIMIT", startedCalls);
            List<Float> query = vector(text);
            if (query == null) return result(calls >= maximumCalls ? "NOT_EXECUTED" : "FAILED", "UNKNOWN", null, null,
                    null, "COSINE", calls >= maximumCalls ? "EMBEDDING_BUDGET_EXCEEDED" : "EMBEDDING_FAILED", startedCalls);
            double best = -2.0;
            Candidate matched = null;
            boolean dimensionMismatch = false;
            boolean incomplete = false;
            String incompleteReason = null;
            for (Candidate candidate : candidates) {
                List<Float> other = vector(candidate.text());
                if (other == null) { incomplete = true; incompleteReason = calls >= maximumCalls ? "EMBEDDING_BUDGET_EXCEEDED" : "EMBEDDING_FAILED"; break; }
                if (query.size() != other.size()) { dimensionMismatch = true; incomplete = true; incompleteReason = "VECTOR_DIMENSION_MISMATCH"; continue; }
                Double similarity = cosine(query, other);
                if (similarity != null && similarity > best) { best = similarity; matched = candidate; }
            }
            if (matched == null) {
                if (corpusIncompleteReason != null) return result("PARTIAL", "UNKNOWN", null, null, null,
                        "COSINE", corpusIncompleteReason, startedCalls);
                if (dimensionMismatch) return result("PARTIAL", "UNKNOWN", null, null, null,
                        "COSINE", "VECTOR_DIMENSION_MISMATCH", startedCalls);
                if (incomplete) return result("PARTIAL", "UNKNOWN", null, null, null,
                        "COSINE", incompleteReason, startedCalls);
                return result("CHECKED_NO_MATCH", "NONE", null, null, null, "COSINE", null, startedCalls);
            }
            boolean risk = best >= threshold;
            String level = risk ? "HIGH" : best >= Math.max(-1.0, threshold - 0.05) ? "LOW" : "NONE";
            String status = incomplete || corpusIncompleteReason != null ? "PARTIAL" : "CHECKED";
            return result(status, level, matched.type(), matched.id(), best, "COSINE",
                    incompleteReason == null ? corpusIncompleteReason : incompleteReason, startedCalls);
        }

        int calls() { return calls; }
        int cachedVectorCount() { return vectors.size(); }
        int candidateCount() { return candidates.size(); }

        private List<Float> vector(String text) {
            String key = hash(normalize(text));
            List<Float> cached = vectors.get(key);
            if (cached != null) return cached;
            if (failedVectors.contains(key)) return null;
            if (calls >= maximumCalls) return null;
            try {
                calls++;
                List<Float> value = vectorizer.embed(text);
                if (value == null || value.isEmpty() || value.stream().anyMatch(v -> v == null || !Float.isFinite(v))) { failedVectors.add(key); return null; }
                double norm = 0;
                for (float v : value) norm += (double) v * v;
                if (norm == 0 || !Double.isFinite(norm)) { failedVectors.add(key); return null; }
                vectors.put(key, List.copyOf(value));
                return value;
            } catch (RuntimeException failure) {
                failedVectors.add(key);
                return null;
            }
        }

        private Detection result(String status, String risk, String matchedType, String matchedId,
                Double similarity, String method, String reason, int startedCalls) {
            return new Detection(status, risk, matchedType, matchedId, similarity, method,
                    vectorizer == null ? null : vectorizer.modelKey(), reason, calls - startedCalls);
        }
    }

    static Double cosine(List<Float> left, List<Float> right) {
        if (left == null || right == null || left.isEmpty() || left.size() != right.size()) return null;
        double dot = 0, leftNorm = 0, rightNorm = 0;
        for (int i = 0; i < left.size(); i++) {
            Float a = left.get(i), b = right.get(i);
            if (a == null || b == null || !Float.isFinite(a) || !Float.isFinite(b)) return null;
            dot += (double) a * b; leftNorm += (double) a * a; rightNorm += (double) b * b;
        }
        if (leftNorm == 0 || rightNorm == 0) return null;
        double value = dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
        return Double.isFinite(value) ? Math.max(-1.0, Math.min(1.0, value)) : null;
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC)
                .replaceAll("\\s+", " ").strip();
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception failure) { throw new IllegalStateException("Could not hash semantic cache key", failure); }
    }
}
