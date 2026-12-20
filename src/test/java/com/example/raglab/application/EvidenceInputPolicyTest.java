package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class EvidenceInputPolicyTest {
    private ChunkSearchHit hit(String document, int index, String content, int start) {
        return new ChunkSearchHit(document, "generation", document + ".txt", "TEXT", index,
                content, start, start + content.length(), List.of(), 1.0);
    }

    @Test
    void keepsShortPassagesCompleteAndDoesNotTreatPlainWordsOrNumbersAsTargets() {
        var candidate = hit("a", 0, "A ordinary technical passage contains 69 minutes.", 0);
        var plan = EvidenceInputPolicy.prepare("How many minutes does it take?", List.of(candidate));
        assertThat(plan.targets()).isEmpty();
        assertThat(plan.fragments().get(0).text()).isEqualTo(candidate.content());
        assertThat(plan.fragments().get(0).strategy()).isEqualTo("FULL");
    }

    @Test
    void retainsIdentifierAndFactsAfterTheOldInputAndAnswerLimits() {
        String content = "x".repeat(1_700) + " Batch ABC12 has interval 69 and cabinet K72. ";
        var plan = EvidenceInputPolicy.prepare("What is the interval for ABC12?",
                List.of(hit("a", 0, content, 0)));
        assertThat(plan.fragments().get(0).text()).isEqualTo(content);
        assertThat(plan.fragments().get(0).targetInInput()).isTrue();
        assertThat(plan.fragments().get(0).association()).isEqualTo(
                EvidenceInputPolicy.Association.EXACT_MATCH);
    }

    @Test
    void identifierBoundariesDoNotMatchLongerCodes() {
        var plan = EvidenceInputPolicy.prepare("Facts for ABC12?",
                List.of(hit("a", 0, "ABC123 is a separate record.", 0)));
        assertThat(plan.fragments().get(0).association()).isEqualTo(
                EvidenceInputPolicy.Association.UNKNOWN);
        assertThat(plan.fragments().get(0).targetInInput()).isFalse();
    }

    @Test
    void conflictingAssignedTargetIsDifferentFromAnUnrelatedMention() {
        var plan = EvidenceInputPolicy.prepare("What is the interval for ABC12?", List.of(
                hit("a", 0, "ABC13 is assigned interval 42.", 0),
                hit("b", 0, "ABC13 appears in an index.", 0)));
        assertThat(plan.fragments().get(0).association()).isEqualTo(
                EvidenceInputPolicy.Association.CONFLICT);
        assertThat(plan.fragments().get(1).association()).isEqualTo(
                EvidenceInputPolicy.Association.UNKNOWN);
    }

    @Test
    void multipleTargetsCanEachBeExactMatches() {
        var plan = EvidenceInputPolicy.prepare("Compare ABC12 with ABC13", List.of(
                hit("a", 0, "ABC12 is assigned interval 42.", 0),
                hit("b", 0, "ABC13 is assigned interval 69.", 0)));
        assertThat(plan.targets()).containsExactly("ABC12", "ABC13");
        assertThat(plan.fragments()).extracting(EvidenceInputPolicy.Fragment::association)
                .containsExactly(EvidenceInputPolicy.Association.EXACT_MATCH,
                        EvidenceInputPolicy.Association.EXACT_MATCH);
    }

    @Test
    void originalQuestionIdentifierWinsOverConflictingRewrite() {
        var plan = EvidenceInputPolicy.prepare(
                "Resolved question: What is the interval for ABC13?\nOriginal user question: "
                        + "What is the interval for ABC12?",
                List.of(hit("a", 0, "ABC12 is assigned interval 69.", 0)));
        assertThat(plan.targets()).containsExactly("ABC12");
        assertThat(plan.fragments().get(0).association()).isEqualTo(
                EvidenceInputPolicy.Association.EXACT_MATCH);
    }

    @Test
    void adjacentContinuationIsAssociatedOnlyWithinTheSameGeneration() {
        String first = "ABC12 begins here.";
        var plan = EvidenceInputPolicy.prepare("Explain ABC12", List.of(
                hit("a", 0, first, 0),
                hit("a", 1, "The interval is 42.", first.length()),
                hit("b", 1, "The interval is 69.", first.length())));
        assertThat(plan.fragments()).extracting(EvidenceInputPolicy.Fragment::association)
                .containsExactly(EvidenceInputPolicy.Association.EXACT_MATCH,
                        EvidenceInputPolicy.Association.ASSOCIATED,
                        EvidenceInputPolicy.Association.UNKNOWN);
    }

    @Test
    void longPassagesUseSeparatedWindowsIncludingTheIdentifierNearTheEnd() {
        String content = "start " + "x".repeat(5_000) + " ABC12 has interval 42. "
                + "y".repeat(2_000);
        var fragment = EvidenceInputPolicy.prepare("What is the interval for ABC12?",
                List.of(hit("a", 0, content, 0))).fragments().get(0);
        assertThat(fragment.truncated()).isTrue();
        assertThat(fragment.text()).contains("ABC12 has interval 42");
        assertThat(fragment.targetInInput()).isTrue();
        assertThat(fragment.text().length()).isLessThanOrEqualTo(3_000);
    }

    @Test
    void distantWindowsAreExplicitlySeparatedForOrdinaryQuestions() {
        String content = "begin" + "x".repeat(5_000) + "middle" + "y".repeat(5_000) + "end";
        var fragment = EvidenceInputPolicy.prepare("Explain the procedure",
                List.of(hit("a", 0, content, 0))).fragments().get(0);
        assertThat(fragment.text()).contains("[Omitted source text; nonadjacent passages]");
        assertThat(fragment.ranges()).hasSizeGreaterThan(1);
        assertThat(fragment.association()).isEqualTo(EvidenceInputPolicy.Association.UNKNOWN);
    }

    @Test
    void mixedTargetsInOnePassageRemainUnknownForFactAttribution() {
        var fragment = EvidenceInputPolicy.prepare("What is the interval for ABC12?",
                List.of(hit("a", 0, "ABC12 is introduced. ABC13 is assigned interval 42.", 0)))
                .fragments().get(0);
        assertThat(fragment.association()).isEqualTo(EvidenceInputPolicy.Association.UNKNOWN);
        assertThat(fragment.targetInSource()).isTrue();
    }
}
