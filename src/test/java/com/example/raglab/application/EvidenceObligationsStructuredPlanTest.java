package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvidenceObligationsStructuredPlanTest {
    @Test
    void keepsDifferentFactsForTheSameTargetAsSeparateNeeds() {
        ChatRoutingDecision.FactRequirement acceptance = new ChatRoutingDecision.FactRequirement(
                List.of("service"), "service request", "allowed duration", "", true,
                "Example Entity", "ORGANIZATION", "accept the request", "", "minutes",
                "CURRENT_MESSAGE", "CURRENT_MESSAGE", "VALID", false, "");
        ChatRoutingDecision.FactRequirement completion = new ChatRoutingDecision.FactRequirement(
                List.of("service"), "service request", "allowed duration", "", true,
                "Example Entity", "ORGANIZATION", "complete the work", "", "minutes",
                "CURRENT_MESSAGE", "CURRENT_MESSAGE", "VALID", false, "");
        ChatRoutingDecision decision = new ChatRoutingDecision(ChatRoute.DOCUMENT, "service duration",
                "Facts requested", null, Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of(), List.of(acceptance, completion), true);

        EvidenceObligations obligations = EvidenceObligations.build(
                "How long to accept the request and complete the work?", "service duration", List.of(), decision);

        assertThat(obligations.needs()).hasSize(2);
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::action)
                .containsExactly("accept the request", "complete the work");
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::fact)
                .containsOnly("allowed duration");
    }

    @Test
    void keepsTargetToFactMappingWithoutCartesianExpansion() {
        ChatRoutingDecision.FactRequirement first = new ChatRoutingDecision.FactRequirement(
                List.of("Target A"), "service A", "duration", "", true,
                "", "UNKNOWN", "complete service A", "", "minutes", "UNKNOWN", "CURRENT_MESSAGE",
                "NOT_RETURNED", false, "");
        ChatRoutingDecision.FactRequirement second = new ChatRoutingDecision.FactRequirement(
                List.of("Target B"), "service B", "fee", "", true,
                "", "UNKNOWN", "issue service B", "", "credits", "UNKNOWN", "CURRENT_MESSAGE",
                "NOT_RETURNED", false, "");
        ChatRoutingDecision decision = new ChatRoutingDecision(ChatRoute.DOCUMENT, "compare A and B",
                "Facts requested", null, Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of(), List.of(first, second), true);

        EvidenceObligations obligations = EvidenceObligations.build(
                "Compare duration for Target A and fee for Target B", "compare A and B", List.of(), decision);

        assertThat(obligations.needs()).hasSize(2);
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::target)
                .containsExactly("Target A", "Target B");
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::fact)
                .containsExactly("duration", "fee");
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::action)
                .containsExactly("complete service A", "issue service B");
        assertThat(obligations.needs()).allMatch(need -> !need.open() && !need.completenessRequired());
    }

    @Test
    void metadataNeverPopulatesExpectedUserSubject() {
        ChatRoutingDecision.FactRequirement requirement = new ChatRoutingDecision.FactRequirement(
                List.of("item"), "service", "validity", "", true,
                "", "LOCATION", "use service", "", "minutes", "UNKNOWN", "CURRENT_MESSAGE",
                "EMPTY", false, "");
        ChatRoutingDecision decision = new ChatRoutingDecision(ChatRoute.DOCUMENT, "validity",
                "Facts requested", null, Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of(), List.of(requirement), true);
        DocumentProfileHit profile = new DocumentProfileHit("doc", "doc.txt", "",
                "Subject: Candidate Location", 0.8);

        EvidenceObligations obligations = EvidenceObligations.build(
                "How long is the service valid?", "validity", List.of(profile), decision);

        assertThat(obligations.needs()).singleElement().satisfies(need -> {
            assertThat(need.subject()).isEmpty();
            assertThat(need.subjectType()).isEqualTo("LOCATION");
            assertThat(need.subjectFieldStatus()).isEqualTo("EMPTY");
        });
    }
}
