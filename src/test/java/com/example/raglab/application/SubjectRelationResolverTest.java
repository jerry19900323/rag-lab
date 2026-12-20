package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class SubjectRelationResolverTest {
    @Test
    void exactExplicitSubjectMatchesAfterUnicodeAndWhitespaceNormalization() {
        EvidenceObligations.Need need = need("Ａster  Unit", "LOCATION");

        var result = SubjectRelationResolver.compare(need, List.of("Aster Unit"));

        assertThat(result.status()).isEqualTo(SubjectRelationResolver.Status.MATCH);
        assertThat(result.comparable()).isTrue();
        assertThat(result.ruleId()).isEqualTo("NORMALIZED_EXPLICIT_SUBJECT_EQUALITY");
    }

    @Test
    void businessDescriptionIsNotComparedAsCanonicalSubject() {
        EvidenceObligations.Need need = new EvidenceObligations.Need("N1", "Aster Unit replacement service",
                "replacement service", "validity", "after loss", false,
                EvidenceObligations.Scope.EXPLICIT_TARGET, true, false, "ROUTING_FACT_REQUIREMENTS",
                "Aster Unit", "LOCATION");

        var result = SubjectRelationResolver.compare(need, List.of("Aster Unit"));

        assertThat(result.status()).isEqualTo(SubjectRelationResolver.Status.MATCH);
    }

    @Test
    void unequalNaturalNamesRemainUnknownWithoutReliableIdentityMapping() {
        var result = SubjectRelationResolver.compare(need("Silver Lake", "LOCATION"), List.of("Aster Unit"));

        assertThat(result.status()).isEqualTo(SubjectRelationResolver.Status.UNKNOWN);
        assertThat(result.comparable()).isFalse();
        assertThat(result.ruleId()).isEqualTo("NO_RELIABLE_COMPARISON");
    }

    @Test
    void missingAndAmbiguousCandidateSubjectsRemainUnknown() {
        assertThat(SubjectRelationResolver.compare(need("Aster Unit", "LOCATION"), List.of()).status())
                .isEqualTo(SubjectRelationResolver.Status.UNKNOWN);
        assertThat(SubjectRelationResolver.compare(need("Aster Unit", "LOCATION"),
                List.of("Aster Unit", "Another Unit")).status())
                .isEqualTo(SubjectRelationResolver.Status.UNKNOWN);
    }

    @Test
    void distinctStableIdentifiersAreAConfirmedConflict() {
        var result = SubjectRelationResolver.compare(need("LXQ8102", "OTHER"), List.of("LXQ8104"));

        assertThat(result.status()).isEqualTo(SubjectRelationResolver.Status.MISMATCH);
        assertThat(result.comparable()).isTrue();
        assertThat(result.ruleId()).isEqualTo("STABLE_IDENTIFIER_DIFFERENCE");
    }

    private EvidenceObligations.Need need(String subject, String type) {
        return new EvidenceObligations.Need("N1", "a service description", "service", "validity", "",
                false, EvidenceObligations.Scope.EXPLICIT_TARGET, true, false, "ROUTING_FACT_REQUIREMENTS",
                subject, type);
    }
}
