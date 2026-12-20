package com.example.raglab.application;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

/** Shared categorical contract used by the evidence prompt and Java response validation. */
final class EvidenceReviewProtocol {
    enum Relation { IRRELEVANT, RELATED_UNSUPPORTED, SUPPORTED, UNCERTAIN, CONTRADICTED }
    enum NeedCoverage { COMPLETE, PARTIAL, UNSUPPORTED, UNKNOWN, INVALID }
    enum EntityStatus { MATCH, MISMATCH, UNKNOWN, NOT_APPLICABLE }
    enum AttributeStatus { MATCH, MISMATCH, MISSING, UNKNOWN, NOT_APPLICABLE }
    enum ConditionStatus { MATCH, MISMATCH, UNKNOWN, NOT_APPLICABLE }
    enum Reason {
        DIRECT_SUPPORT, OBJECT_MISMATCH, SUBJECT_MISMATCH, ATTRIBUTE_MISMATCH, ATTRIBUTE_MISSING,
        CONDITION_MISMATCH, IDENTIFIER_MISMATCH, VERSION_MISMATCH, CONTRADICTS_USER_PREMISE,
        AMBIGUOUS, OTHER
    }

    private static final Map<String, String> RELATION_CODES = Map.of(
            "I", "IRRELEVANT", "R", "RELATED_UNSUPPORTED", "S", "SUPPORTED", "U", "UNCERTAIN",
            "C", "CONTRADICTED");
    private static final Map<String, String> NEED_COVERAGE_CODES = Map.of(
            "F", "COMPLETE", "P", "PARTIAL", "N", "UNSUPPORTED", "U", "UNKNOWN");
    private static final Map<String, String> ENTITY_CODES = Map.of(
            "M", "MATCH", "X", "MISMATCH", "U", "UNKNOWN", "N", "NOT_APPLICABLE");
    private static final Map<String, String> ATTRIBUTE_CODES = Map.of(
            "M", "MATCH", "X", "MISMATCH", "L", "MISSING", "U", "UNKNOWN", "N", "NOT_APPLICABLE");
    private static final Map<String, String> CONDITION_CODES = Map.of(
            "M", "MATCH", "X", "MISMATCH", "U", "UNKNOWN", "N", "NOT_APPLICABLE");
    private static final Map<String, String> REASON_CODES = Map.ofEntries(
            Map.entry("D", "DIRECT_SUPPORT"), Map.entry("OM", "OBJECT_MISMATCH"),
            Map.entry("SM", "SUBJECT_MISMATCH"), Map.entry("AM", "ATTRIBUTE_MISMATCH"),
            Map.entry("AL", "ATTRIBUTE_MISSING"), Map.entry("CM", "CONDITION_MISMATCH"),
            Map.entry("IM", "IDENTIFIER_MISMATCH"), Map.entry("VM", "VERSION_MISMATCH"),
            Map.entry("CP", "CONTRADICTS_USER_PREMISE"), Map.entry("A", "AMBIGUOUS"),
            Map.entry("O", "OTHER"));

    private EvidenceReviewProtocol() {}

    static String values(Class<? extends Enum<?>> type) {
        return Arrays.stream(type.getEnumConstants()).map(Enum::name).collect(Collectors.joining(", "));
    }

    static Map<String, String> codes(Class<? extends Enum<?>> type) {
        if (type == Relation.class) return RELATION_CODES;
        if (type == NeedCoverage.class) return NEED_COVERAGE_CODES;
        if (type == EntityStatus.class) return ENTITY_CODES;
        if (type == AttributeStatus.class) return ATTRIBUTE_CODES;
        if (type == ConditionStatus.class) return CONDITION_CODES;
        if (type == Reason.class) return REASON_CODES;
        throw new IllegalArgumentException("Unsupported evidence protocol category");
    }

    static String decode(Class<? extends Enum<?>> type, String codeOrValue) {
        if (codeOrValue == null) return null;
        Map<String, String> values = codes(type);
        if (values.containsKey(codeOrValue)) return values.get(codeOrValue);
        for (String value : values.values()) if (value.equals(codeOrValue)) return value;
        return null;
    }

    static String normalizeKnownFieldAlias(String field, String value) {
        if ("condition".equals(field) && "CONDITION_MISMATCH".equals(value))
            return ConditionStatus.MISMATCH.name();
        return null;
    }

    static String codeDefinitions(Class<? extends Enum<?>> type) {
        return codes(type).entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining(", "));
    }
}
