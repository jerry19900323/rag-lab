package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class EvidenceReviewProtocolTest {
    @Test
    void shortCodesMapToTheExistingPublicEnums() {
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Relation.class, "S"))
                .isEqualTo("SUPPORTED");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Relation.class, "C"))
                .isEqualTo("CONTRADICTED");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.EntityStatus.class, "X"))
                .isEqualTo("MISMATCH");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.AttributeStatus.class, "L"))
                .isEqualTo("MISSING");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.ConditionStatus.class, "N"))
                .isEqualTo("NOT_APPLICABLE");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Reason.class, "AM"))
                .isEqualTo("ATTRIBUTE_MISMATCH");
    }

    @Test
    void everyDefinedCodeRoundTripsWithoutChangingTraceEnums() {
        assertCodes(EvidenceReviewProtocol.Relation.class);
        assertCodes(EvidenceReviewProtocol.EntityStatus.class);
        assertCodes(EvidenceReviewProtocol.AttributeStatus.class);
        assertCodes(EvidenceReviewProtocol.ConditionStatus.class);
        assertCodes(EvidenceReviewProtocol.Reason.class);
    }

    @Test
    void oldLongEnumValuesRemainParseable() {
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Relation.class, "SUPPORTED"))
                .isEqualTo("SUPPORTED");
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Reason.class, "ATTRIBUTE_MISMATCH"))
                .isEqualTo("ATTRIBUTE_MISMATCH");
    }

    @Test
    void unknownCodeCannotMapToSupport() {
        assertThat(EvidenceReviewProtocol.decode(EvidenceReviewProtocol.Relation.class, "Z")).isNull();
    }

    @Test
    void representativeCompactResponseUsesLessOutputThanLongEnumProtocol() throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        Map<String, Object> longResponse = Map.of("s", "PARTIAL", "items", List.of(Map.of("id", "N1",
                "judgments", List.of(Map.of("p", 1, "relation", "RELATED_UNSUPPORTED", "subject", "MATCH",
                        "object", "MATCH", "attribute", "MISSING", "condition", "NOT_APPLICABLE",
                        "reason", "ATTRIBUTE_MISSING")), "note", "The requested attribute is absent."),
                Map.of("id", "N2", "judgments", List.of(Map.of("p", 2, "relation", "SUPPORTED",
                        "subject", "MATCH", "object", "MATCH", "attribute", "MATCH",
                        "condition", "NOT_APPLICABLE", "reason", "DIRECT_SUPPORT")))));
        Map<String, Object> compactResponse = Map.of("s", "PARTIAL", "items", List.of(Map.of("id", "N1",
                "j", List.of(Map.of("p", 1, "r", "R", "s", "M", "o", "M", "a", "L", "c", "N",
                        "x", "AL"))), Map.of("id", "N2", "j", List.of(Map.of("p", 2, "r", "S", "s",
                        "M", "o", "M", "a", "M", "c", "N", "x", "D")))));

        String longJson = mapper.writeValueAsString(longResponse);
        String compactJson = mapper.writeValueAsString(compactResponse);
        assertThat(longJson.length()).isEqualTo(418);
        assertThat(compactJson.length()).isEqualTo(174);
        assertThat(compactJson.length()).isLessThan(longJson.length());
        assertThat((double) compactJson.length() / longJson.length()).isLessThan(0.65);
    }

    private static <E extends Enum<E>> void assertCodes(Class<E> category) {
        EvidenceReviewProtocol.codes(category).forEach((code, value) ->
                assertThat(EvidenceReviewProtocol.decode(category, code)).isEqualTo(value));
    }
}
