package com.example.raglab.application;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/** Applies conservative, explainable subject comparisons using explicitly typed inputs. */
final class SubjectRelationResolver {
    enum Status { MATCH, MISMATCH, UNKNOWN }

    record Assessment(Status status, boolean comparable, String ruleId,
            String expectedSource, String candidateSource, String expectedType,
            String candidateType, String reason) {}

    private SubjectRelationResolver() {}

    static Assessment compare(EvidenceObligations.Need need, List<String> candidateSubjects) {
        String expected = need == null ? "" : normalize(need.subject());
        List<String> candidates = candidateSubjects == null ? List.of()
                : candidateSubjects.stream().map(SubjectRelationResolver::normalize)
                        .filter(value -> !value.isEmpty()).distinct().toList();
        String expectedType = need == null ? "UNKNOWN" : type(need.subjectType());
        if (expected.isEmpty() || candidates.isEmpty())
            return unknown(expected.isEmpty() ? "EXPECTED_SUBJECT_UNAVAILABLE" : "CANDIDATE_SUBJECT_UNAVAILABLE",
                    expectedType, candidateSubjects == null || candidateSubjects.isEmpty()
                            ? "UNKNOWN" : "SUBJECT", !expected.isEmpty(), !candidates.isEmpty());
        if (candidates.size() == 1 && candidates.contains(expected))
            return new Assessment(Status.MATCH, true, "NORMALIZED_EXPLICIT_SUBJECT_EQUALITY",
                    "ROUTING_SUBJECT", "DOCUMENT_METADATA_SUBJECT", expectedType, "SUBJECT", "EXACT_VALUE_MATCH");
        if (candidates.size() == 1 && expectedType.equals("SUBJECT"))
            return new Assessment(Status.MISMATCH, true, "EXPLICIT_METADATA_SUBJECT_DIFFERENCE",
                    "QUESTION_SUBJECT", "DOCUMENT_METADATA_SUBJECT", expectedType, "SUBJECT",
                    "DISTINCT_EXPLICIT_SUBJECT_VALUES");

        List<String> expectedIds = EvidenceInputPolicy.identifiers(need.subject());
        List<String> candidateIds = candidates.size() == 1
                ? EvidenceInputPolicy.identifiers(candidateSubjects.get(0)) : List.of();
        if (candidates.size() == 1 && expectedIds.size() == 1 && candidateIds.size() == 1
                && sameIdentifierFamily(expectedIds.get(0), candidateIds.get(0))) {
            return new Assessment(Status.MISMATCH, true, "STABLE_IDENTIFIER_DIFFERENCE",
                    "ROUTING_SUBJECT", "DOCUMENT_METADATA_SUBJECT", expectedType, "SUBJECT",
                    "DISTINCT_EXPLICIT_IDENTIFIERS");
        }
        return unknown("NATURAL_NAME_DIFFERENCE_NOT_PROOF_OF_ENTITY_CONFLICT", expectedType, "SUBJECT",
                true, true);
    }

    static Assessment compareExplicit(String expectedSubject, String expectedType,
            List<String> candidateSubjects) {
        return compare(new EvidenceObligations.Need("N1", "", "", "", "", false,
                EvidenceObligations.Scope.ROUTED_FACT, true, false, "DIRECT_SUBJECT_CONTEXT",
                expectedSubject, expectedType), candidateSubjects);
    }

    private static Assessment unknown(String reason, String expectedType, String candidateType,
            boolean expectedAvailable, boolean candidateAvailable) {
        return new Assessment(Status.UNKNOWN, false, "NO_RELIABLE_COMPARISON",
                expectedAvailable ? "ROUTING_SUBJECT" : "UNAVAILABLE",
                candidateAvailable ? "DOCUMENT_METADATA_SUBJECT" : "UNAVAILABLE",
                expectedType, candidateType, reason);
    }

    private static String normalize(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFKC).strip()
                .replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String type(String value) {
        return value == null || value.isBlank() ? "UNKNOWN" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean sameIdentifierFamily(String left, String right) {
        String leftFamily = left.toUpperCase(Locale.ROOT).replaceFirst("[0-9].*$", "");
        String rightFamily = right.toUpperCase(Locale.ROOT).replaceFirst("[0-9].*$", "");
        return !leftFamily.isBlank() && leftFamily.equals(rightFamily);
    }
}
