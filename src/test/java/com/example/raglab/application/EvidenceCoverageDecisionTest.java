package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvidenceCoverageDecisionTest {
    private ChunkSearchHit hit(String id) {
        return new ChunkSearchHit(id, "version-1", id + ".txt", "TEXT", 0,
                "The requested fact is established.", 0, 34, List.of(), 0.8);
    }

    private ChatCompletionClient.SourceJudgment supported(ChunkSearchHit hit, String needId,
            EvidenceSufficiency suggestion, Map<String, String> coverage) {
        EvidenceRelationJudgment relation = new EvidenceRelationJudgment(needId, 2, "SUPPORTED", "MATCH",
                "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT", "ACCEPTED", "VALID_RELATION");
        return new ChatCompletionClient.SourceJudgment(hit, true, "Validated support",
                EvidenceSufficiency.SUFFICIENT,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                List.of(needId), true, suggestion, List.of(), List.of(relation), coverage);
    }

    private EvidenceObligations completeIntervalObligations() {
        List<ChatRoutingDecision.FactRequirement> requirements = List.of(
                new ChatRoutingDecision.FactRequirement(List.of("ABC12"), "interval", "interval", "", true),
                new ChatRoutingDecision.FactRequirement(List.of("ABC13"), "interval", "interval", "", true));
        return EvidenceObligations.build("Compare ABC12 and ABC13 intervals.", "Compare ABC12 and ABC13 intervals.",
                List.of(), List.of(), requirements, true);
    }

    @Test
    void completeOpenQuestionOverridesConservativeOverallSuggestionWithoutLosingConflictTrace() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "How long does the issued access credential remain valid?", "", List.of());
        assertThat(obligations.needs()).singleElement().satisfies(need -> {
            assertThat(need.open()).isTrue();
            assertThat(need.scope()).isEqualTo(EvidenceObligations.Scope.OPEN_QUESTION);
        });

        var decision = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("verified"), "N1", EvidenceSufficiency.INSUFFICIENT,
                        Map.of("N1", "COMPLETE"))));

        assertThat(decision.relationCoverageStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(decision.supportedNeedIds()).containsExactly("N1");
        assertThat(decision.uncoveredNeedIds()).isEmpty();
        assertThat(decision.coverageConflict()).isTrue();
        assertThat(decision.reason()).isEqualTo("ALL_NEEDS_COMPLETE_MODEL_SUGGESTION_DISAGREES");
    }

    @Test
    void openQuestionWithOnlyPartialCompletenessRemainsPartial() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "Compare the terms and limitations for the service.", "", List.of());

        var decision = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("partial"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "PARTIAL"))));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.partiallySupportedNeedIds()).containsExactly("N1");
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
    }

    @Test
    void openQuestionCannotBecomeCompleteWhenCompletenessIsMissingOrInvalid() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "Explain the applicable service terms.", "", List.of());

        var missing = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("missing"), "N1", EvidenceSufficiency.SUFFICIENT, Map.of())));
        var invalid = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("invalid"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "NOT_A_STATUS"))));

        assertThat(missing.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(invalid.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
    }

    @Test
    void explicitNeedsRequireEveryNeedAndRetainPartialCoverage() {
        EvidenceObligations obligations = completeIntervalObligations();
        assertThat(obligations.needs()).hasSize(2);

        var decision = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("first"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "COMPLETE"))));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.supportedNeedIds()).containsExactly("N1");
        assertThat(decision.uncoveredNeedIds()).containsExactly("N2");
    }

    @Test
    void unknownNeedCoverageCannotCountAsCompleteForAnExplicitIndependentFact() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "How long is service availability?", "How long is service availability?", List.of(), List.of(),
                List.of(new ChatRoutingDecision.FactRequirement(List.of("service"), "service", "duration", "",
                        true)), true);
        assertThat(obligations.needs()).singleElement().satisfies(need -> {
            assertThat(need.completenessRequired()).isFalse();
            assertThat(need.independentlyVerifiable()).isTrue();
        });

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(
                supported(hit("unknown-coverage"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "UNKNOWN"))));

        assertThat(decision.relationCoverageStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.supportedNeedIds()).containsExactly("N1");
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
        assertThat(decision.partiallySupportedNeedIds()).containsExactly("N1");
    }

    @Test
    void allExplicitNeedsCanBeCompleteDespiteConservativeModelSuggestion() {
        EvidenceObligations obligations = completeIntervalObligations();
        assertThat(obligations.needs()).hasSize(2);

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(
                supported(hit("first"), "N1", EvidenceSufficiency.INSUFFICIENT, Map.of("N1", "COMPLETE")),
                supported(hit("second"), "N2", EvidenceSufficiency.INSUFFICIENT, Map.of("N2", "COMPLETE"))));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(decision.supportedNeedIds()).containsExactly("N1", "N2");
        assertThat(decision.uncoveredNeedIds()).isEmpty();
        assertThat(decision.coverageConflict()).isTrue();
    }

    @Test
    void contradictoryCompletenessReportsCannotUpgradeAnOpenNeed() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "Explain the applicable terms for this request.", "", List.of());

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(
                supported(hit("complete"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "COMPLETE")),
                supported(hit("partial"), "N1", EvidenceSufficiency.SUFFICIENT,
                        Map.of("N1", "PARTIAL"))));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.coverageConflict()).isTrue();
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
    }

    @Test
    void modelSuggestionCannotReplaceMissingValidatedSupport() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "What is the interval for AB12?", "", List.of());
        var unsupported = new ChatCompletionClient.SourceJudgment(hit("unrelated"), false,
                "Related but unsupported", EvidenceSufficiency.SUFFICIENT,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                List.of(), true, EvidenceSufficiency.SUFFICIENT, List.of(), List.of(), Map.of());

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(unsupported));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.INSUFFICIENT);
        assertThat(decision.supportedNeedIds()).isEmpty();
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
        assertThat(decision.coverageConflict()).isTrue();
    }

    @Test
    void uncertainRelationshipDoesNotCountAsValidatedSupport() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "What is the interval for ABC12?", "", List.of());
        var uncertain = new ChatCompletionClient.SourceJudgment(hit("uncertain"), false,
                "Uncertain relation", EvidenceSufficiency.PARTIAL,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                List.of(), true, EvidenceSufficiency.PARTIAL, List.of("N1"), List.of(), Map.of());

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(uncertain));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.supportedNeedIds()).isEmpty();
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
    }

    @Test
    void partialCompletenessSuggestionWithoutValidatedRelationIsInsufficient() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "Explain the applicable terms for this request.", "", List.of());
        var rejected = new ChatCompletionClient.SourceJudgment(hit("unsupported"), false,
                "No validated support", EvidenceSufficiency.PARTIAL,
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable(), true, false,
                List.of(), true, EvidenceSufficiency.PARTIAL, List.of(), List.of(),
                Map.of("N1", "PARTIAL"));

        var decision = EvidenceCoverageDecision.calculate(obligations, List.of(rejected));

        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.INSUFFICIENT);
        assertThat(decision.supportedNeedIds()).isEmpty();
        assertThat(decision.uncoveredNeedIds()).containsExactly("N1");
    }

    @Test
    void partialSuggestionWithUncertifiedFactPlanCannotBeOverriddenByOneMergedNeed() {
        EvidenceObligations obligations = EvidenceObligations.build(
                "For ABC12, provide the duration and fee.", "For ABC12, provide the duration and fee.", List.of(),
                List.of("duration"));
        assertThat(obligations.needs()).singleElement().satisfies(need -> {
            assertThat(need.open()).isTrue();
            assertThat(need.completenessRequired()).isTrue();
        });

        var decision = EvidenceCoverageDecision.calculate(obligations,
                List.of(supported(hit("only-one-fact"), "N1", EvidenceSufficiency.PARTIAL,
                        Map.of("N1", "COMPLETE"))));

        assertThat(decision.relationCoverageStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(decision.finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(decision.coverageConflict()).isTrue();
        assertThat(decision.reason()).isEqualTo("PARTIAL_SUGGESTION_UNCERTIFIED_NEED_PLAN");
    }
}
