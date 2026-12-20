package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EvaluationSemanticDuplicateDetectorTest {
    @Test void flagsSameBatchAndCrossBatchCandidatesWithoutDeletingThem() {
        AtomicInteger calls = new AtomicInteger();
        var session = session(Map.of("original", List.of(1f, 0f), "paraphrase", List.of(.99f, .01f),
                "later", List.of(.98f, .02f)), calls, 20);
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("DRAFT", "d-1", "original"));
        var withinBatch = session.check("paraphrase");
        assertEquals("HIGH", withinBatch.riskLevel());
        assertEquals("d-1", withinBatch.matchedId());
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("DRAFT", "d-2", "paraphrase"));
        var nextBatch = session.check("later");
        assertEquals("HIGH", nextBatch.riskLevel());
        assertEquals("d-2", nextBatch.matchedId());
        assertEquals(3, session.cachedVectorCount());
    }

    @Test void crossLanguageSimilarityIsOnlyRiskSignal() {
        var session = session(Map.of("请问密码有效多久", List.of(1f, 0f),
                "How long does the code remain valid?", List.of(.97f, .03f)), new AtomicInteger(), 10);
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("CASE", "case-7", "请问密码有效多久"));
        var risk = session.check("How long does the code remain valid?");
        assertEquals("HIGH", risk.riskLevel());
        assertEquals("CHECKED", risk.status());
        assertEquals("CASE", risk.matchedType());
    }

    @Test void similarDifferentSubjectOrFactRemainsAnUnmodifiedCandidateAndOnlyWarns() {
        var session = session(Map.of("subject A validity", List.of(1f, 0f),
                "subject B fee", List.of(.96f, .04f)), new AtomicInteger(), 10);
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("CASE", "case-other", "subject A validity"));
        var risk = session.check("subject B fee");
        assertEquals("HIGH", risk.riskLevel());
        assertEquals("case-other", risk.matchedId());
        assertEquals(1, session.candidateCount());
    }

    @Test void modelFailureAndBudgetExhaustionAreUnknownRatherThanNoDuplicate() {
        var failed = new EvaluationSemanticDuplicateDetector.Session(new EvaluationSemanticDuplicateDetector.Vectorizer() {
            public String modelKey() { return "provider:model:v1"; }
            public List<Float> embed(String text) { throw new IllegalStateException("offline"); }
        }, .92, 5);
        assertEquals("FAILED", failed.check("question").status());
        var limited = session(Map.of("question", List.of(1f, 0f), "prior", List.of(1f, 0f)), new AtomicInteger(), 1);
        limited.add(new EvaluationSemanticDuplicateDetector.Candidate("CASE", "prior", "prior"));
        assertEquals("PARTIAL", limited.check("question").status());
        assertEquals("EMBEDDING_BUDGET_EXCEEDED", limited.check("question").reason());
    }

    @Test void vectorDimensionMismatchNeverCreatesSimilarity() {
        var session = session(Map.of("first", List.of(1f, 0f), "second", List.of(1f, 0f, 0f)), new AtomicInteger(), 10);
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("CASE", "first", "first"));
        session.add(new EvaluationSemanticDuplicateDetector.Candidate("CASE", "second", "second"));
        var result = session.check("first");
        assertEquals("PARTIAL", result.status());
        assertEquals("VECTOR_DIMENSION_MISMATCH", result.reason());
    }

    @Test void cacheIsScopedToSessionAndModelKey() {
        AtomicInteger firstCalls = new AtomicInteger();
        var first = session(Map.of("same", List.of(1f, 0f)), firstCalls, 4);
        first.check("same"); first.check("same");
        assertEquals(1, firstCalls.get());
        AtomicInteger secondCalls = new AtomicInteger();
        var second = new EvaluationSemanticDuplicateDetector.Session(new EvaluationSemanticDuplicateDetector.Vectorizer() {
            public String modelKey() { return "other:model:v2"; }
            public List<Float> embed(String text) { secondCalls.incrementAndGet(); return List.of(0f, 1f); }
        }, .92, 4);
        second.check("same");
        assertEquals(1, secondCalls.get());
    }

    @Test void oversizedContextIsNotSilentlyTruncated() {
        AtomicInteger calls = new AtomicInteger();
        var session = new EvaluationSemanticDuplicateDetector.Session(new EvaluationSemanticDuplicateDetector.Vectorizer() {
            public String modelKey() { return "provider:model:v1"; }
            public List<Float> embed(String text) { calls.incrementAndGet(); return List.of(1f, 0f); }
        }, .92, 5, 8);
        var result = session.check("a question that is too long");
        assertEquals("NOT_EXECUTED", result.status());
        assertEquals("TEXT_EXCEEDS_CONFIGURED_LIMIT", result.reason());
        assertEquals(0, calls.get());
    }

    private EvaluationSemanticDuplicateDetector.Session session(Map<String,List<Float>> vectors, AtomicInteger calls, int budget) {
        return new EvaluationSemanticDuplicateDetector.Session(new EvaluationSemanticDuplicateDetector.Vectorizer() {
            public String modelKey() { return "provider:account:model:v1"; }
            public List<Float> embed(String text) { calls.incrementAndGet(); return vectors.get(text); }
        }, .92, budget);
    }
}
