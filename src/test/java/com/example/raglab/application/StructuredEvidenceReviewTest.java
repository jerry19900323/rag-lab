package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

class StructuredEvidenceReviewTest {
    private final JsonMapper json = new JsonMapper();

    private ChunkSearchHit hit(String id, String text) {
        return new ChunkSearchHit(id, "v1", id + ".txt", "TEXT", 1,
                text, 0, text.length(), List.of(), 1.0);
    }

    @Test
    void recomputesThreeTargetCoverageInsteadOfTrustingAcceptedChunkCount() throws Exception {
        var passages = List.of(hit("a", "LXQ8102 interval 29 minutes."),
                hit("b", "LXQ8104 interval 45 minutes."), hit("c", "LXQ8105 interval 53 minutes."),
                hit("d", "Unrelated archive notes."));
        var obligations = EvidenceObligations.build(
                "Compare LXQ8102 interval, LXQ8104 interval, and LXQ8105 interval.", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":["
                + item("N1", 1) + ",{\"id\":\"N2\",\"judgments\":[]},"
                + "{\"id\":\"N3\",\"judgments\":[]}]}";
        var result = validate(payload, obligations, passages);
        assertThat(result.covered()).containsExactly("N1");
        assertThat(result.missing()).containsExactly("N2", "N3");
        assertThat(result.judgments().get(3).accepted()).isFalse();
        assertThat(result.judgments().get(0).sufficiency()).isEqualTo(EvidenceSufficiency.PARTIAL);
    }

    @Test
    void rejectsSupportedRelationWithObjectMismatchOrMissingAttribute() throws Exception {
        var passage = hit("a", "The employee badge replacement fee is 31 units.");
        var obligations = EvidenceObligations.build("What is the locker access code replacement fee?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\",\"judgments\":["
                + judgment(1, "SUPPORTED", "MATCH", "MISMATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT")
                + "]}]}";
        var result = validate(payload, obligations, List.of(passage));
        assertThat(result.covered()).isEmpty();
        assertThat(result.judgments().get(0).accepted()).isFalse();
        assertThat(result.relations().get(0).validationReason())
                .isEqualTo("LOGICAL_CONTRADICTION:OBJECT_MISMATCH");
    }

    @Test
    void rejectsMissingRequestedAttributeEvenWhenSubjectAndBusinessMatch() throws Exception {
        var passage = hit("a", "Locker access code is valid for 17 minutes.");
        var obligations = EvidenceObligations.build("What fee is charged for a replacement access code?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\",\"judgments\":["
                + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MISSING", "NOT_APPLICABLE", "DIRECT_SUPPORT")
                + "]}]}";
        var result = validate(payload, obligations, List.of(passage));
        assertThat(result.covered()).isEmpty();
        assertThat(result.judgments().get(0).reason()).contains("ATTRIBUTE_MISSING");
    }

    @Test
    void acceptsValidStructuredSupportAndIgnoresModelOverallStatus() throws Exception {
        var passage = hit("a", "LXQ8102 interval is 29 minutes.");
        var obligations = EvidenceObligations.build("What is the interval for LXQ8102?", "", List.of());
        var result = validate("{\"s\":\"INSUFFICIENT\",\"items\":[" + item("N1", 1) + "]}",
                obligations, List.of(passage));
        assertThat(result.covered()).containsExactly("N1");
        assertThat(result.judgments().get(0).sufficiency()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
    }

    @Test
    void matchingExplicitSubjectIsNotRejectedBecauseTargetContainsBusinessDescription() throws Exception {
        var profile = new DocumentProfileHit("doc", "v1", "record.txt", "", "Subject: Aster Unit", null,
                null, 1.0);
        var requirement = new ChatRoutingDecision.FactRequirement(List.of("Aster Unit locker replacement code"),
                "locker replacement code", "validity", "after loss", true, "Aster Unit", "LOCATION");
        var route = new ChatRoutingDecision(ChatRoute.DOCUMENT, "What is the validity?", "Source fact", null,
                java.util.Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED, false, List.of(),
                List.of(requirement), true);
        var obligations = EvidenceObligations.build("Aster Unit locker replacement code validity?",
                "What is the validity?", List.of(profile), route);
        var passage = new ChunkSearchHit("doc", "v1", "record.txt", "TEXT", 0,
                "The Aster Unit locker replacement code is valid for 17 minutes.", 0, 63, List.of(), 1.0);
        var result = validate("{\"s\":\"PARTIAL\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\","
                + "\"judgments\":[" + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH",
                        "NOT_APPLICABLE", "DIRECT_SUPPORT") + "]}]}", obligations, List.of(passage));

        assertThat(result.judgments()).singleElement().satisfies(value -> assertThat(value.accepted()).isTrue());
        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(result.relations().get(0).subjectAssessment()).containsEntry("subjectComparisonStatus", "MATCH");
    }

    @Test
    void reviewerSubjectMismatchStillRejectsNaturalLanguageSubjectRelation() throws Exception {
        var requirement = new ChatRoutingDecision.FactRequirement(List.of("locker code"), "locker code",
                "validity", "", true, "Silver Lake", "LOCATION");
        var route = new ChatRoutingDecision(ChatRoute.DOCUMENT, "What is the validity?", "Source fact", null,
                java.util.Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED, false, List.of(),
                List.of(requirement), true);
        var profile = new DocumentProfileHit("doc", "v1", "record.txt", "", "Subject: Aster Unit", null,
                null, 1.0);
        var obligations = EvidenceObligations.build("Silver Lake locker code validity?", "What is the validity?",
                List.of(profile), route);
        var passage = hit("doc", "The code is valid for 17 minutes.");
        String relation = judgment(1, "RELATED_UNSUPPORTED", "MISMATCH", "MATCH", "MISSING",
                "NOT_APPLICABLE", "SUBJECT_MISMATCH");
        var result = validate("{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"N\","
                + "\"judgments\":[" + relation + "]}]}", obligations, List.of(passage));

        assertThat(result.judgments()).singleElement().satisfies(value -> assertThat(value.accepted()).isFalse());
        assertThat(result.relations().get(0).validationReason()).isEqualTo("REJECTED_RELATED_UNSUPPORTED");
        assertThat(result.relations().get(0).subjectAssessment()).containsEntry("subjectComparisonStatus", "UNKNOWN");
    }

    @Test
    void allowsOneNeedToUseMultipleAuthenticPassages() throws Exception {
        var passages = List.of(hit("a", "The interval is 29 minutes."), hit("b", "The cabinet is K72."));
        var obligations = EvidenceObligations.build("What are the interval and cabinet?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\",\"judgments\":["
                + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT") + ","
                + judgment(2, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT")
                + "]}]}";
        var result = validate(payload, obligations, passages);
        assertThat(result.covered()).containsExactly("N1");
        assertThat(result.judgments()).allMatch(ChatCompletionClient.SourceJudgment::accepted);
    }

    @Test
    void legacyProtocolCannotBecomeAcceptedEvidence() throws Exception {
        var passage = hit("a", "The interval is 29 minutes.");
        var obligations = EvidenceObligations.build("What is the interval?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"supported\":[1],\"uncertain\":[]}]}";
        var result = validate(payload, obligations, List.of(passage));
        assertThat(result.covered()).isEmpty();
        assertThat(result.judgments().get(0).accepted()).isFalse();
        assertThat(result.judgments().get(0).uncertainNeedIds()).containsExactly("N1");
    }

    @Test
    void exactDuplicateRelationIsDeduplicatedButDoesNotBypassNeedCompleteness() throws Exception {
        var passage = hit("a", "A device uses a 12 second interval.");
        var obligations = EvidenceObligations.build("What interval does the device use?", "", List.of());
        String support = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT");
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"judgments\":["
                + support + "," + support + "," + judgment(9, "SUPPORTED", "MATCH", "MATCH", "MATCH",
                        "NOT_APPLICABLE", "DIRECT_SUPPORT") + "]},{\"id\":\"N999\",\"judgments\":["
                + support + "]}]}";
        var result = validate(payload, obligations, List.of(passage));
        assertThat(result.covered()).containsExactly("N1");
        assertThat(result.missing()).containsExactly("N1");
        assertThat(result.relations()).anyMatch(value -> value.validationReason().equals("EXACT_DUPLICATE_IGNORED"));
    }

    @Test
    void conflictingDuplicateRelationsCannotCreateSupport() throws Exception {
        var passage = hit("a", "A device uses a 12 second interval.");
        var obligations = EvidenceObligations.build("What interval does the device use?", "", List.of());
        String support = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE",
                "DIRECT_SUPPORT");
        String conflict = judgment(1, "IRRELEVANT", "MATCH", "MISMATCH", "MATCH", "NOT_APPLICABLE",
                "OBJECT_MISMATCH");
        var result = validate("{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\","
                + "\"judgments\":[" + support + "," + conflict + "]}]}", obligations, List.of(passage));
        assertThat(result.covered()).isEmpty();
        assertThat(result.protocolErrorCount()).isPositive();
        assertThat(result.relations()).anyMatch(value ->
                value.validationReason().equals("DUPLICATE_RELATION_CONFLICT"));
    }

    @Test
    void unknownReasonLikeConditionValueIsRejectedInsteadOfInterpretedAsMatch() throws Exception {
        var passage = hit("a", "The requested service is available for 12 minutes.");
        var obligations = EvidenceObligations.build("How long is the service available?", "", List.of());
        String malformed = "{\"p\":1,\"relation\":\"SUPPORTED\",\"subject\":\"MATCH\","
                + "\"object\":\"MATCH\",\"attribute\":\"MATCH\",\"condition\":\"CM\","
                + "\"reason\":\"DIRECT_SUPPORT\"}";
        var result = validate("{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\","
                + "\"judgments\":[" + malformed + "]}]}", obligations, List.of(passage));
        assertThat(result.judgments().get(0).accepted()).isFalse();
        assertThat(result.relations()).singleElement().satisfies(value -> {
            assertThat(value.validationReason()).isEqualTo("INVALID_ENUM:condition");
            assertThat(value.invalidValue()).isEqualTo("CM");
        });
    }

    @Test
    void normalizesConditionMismatchAliasOnlyInConditionFieldAndNeverAsSupport() throws Exception {
        var passage = hit("a", "The service is available under the listed condition.");
        var obligations = EvidenceObligations.build("How long is the service available?", "", List.of());
        String unsupported = "{\"p\":1,\"relation\":\"RELATED_UNSUPPORTED\",\"subject\":\"MATCH\","
                + "\"object\":\"MATCH\",\"attribute\":\"MISSING\","
                + "\"condition\":\"CONDITION_MISMATCH\",\"reason\":\"CONDITION_MISMATCH\"}";
        var normalized = validate("{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"UNSUPPORTED\",\"judgments\":[" + unsupported + "]}]}", obligations,
                List.of(passage));

        assertThat(normalized.protocolErrorCount()).isZero();
        assertThat(normalized.covered()).isEmpty();
        assertThat(normalized.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.INSUFFICIENT);
        assertThat(normalized.relations()).singleElement().satisfies(value -> {
            assertThat(value.condition()).isEqualTo("MISMATCH");
            assertThat(value.relation()).isEqualTo("RELATED_UNSUPPORTED");
            assertThat(value.validationStatus()).isEqualTo("REJECTED");
            assertThat(value.validationReason()).startsWith("PROTOCOL_NORMALIZED:condition:");
        });

        String wrongField = unsupported.replace("\"object\":\"MATCH\"",
                "\"object\":\"CONDITION_MISMATCH\"")
                .replace("\"condition\":\"CONDITION_MISMATCH\"", "\"condition\":\"MISMATCH\"");
        var invalid = validate("{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"UNSUPPORTED\",\"judgments\":[" + wrongField + "]}]}", obligations,
                List.of(passage));
        assertThat(invalid.protocolErrorCount()).isPositive();
        assertThat(invalid.covered()).isEmpty();
        assertThat(invalid.relations()).anySatisfy(value ->
                assertThat(value.validationReason()).isEqualTo("INVALID_ENUM:object"));
    }

    @Test
    void missingAndUnknownCompletenessAreDiagnosedAndNeverPromoted() throws Exception {
        var passage = hit("a", "The access interval is 17 minutes.");
        var obligations = EvidenceObligations.build("How long is the access interval?", "", List.of());
        String relation = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE",
                "DIRECT_SUPPORT");
        var missing = validate("{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"judgments\":["
                + relation + "]}]}", obligations, List.of(passage));
        var unknown = validate("{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"CM\",\"judgments\":[" + relation + "]}]}", obligations, List.of(passage));

        assertThat(missing.protocolErrorCount()).isPositive();
        assertThat(missing.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(unknown.protocolErrorCount()).isPositive();
        assertThat(unknown.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
    }

    @Test
    void explicitUnsupportedNeedCoverageContradictsSupportedRelation() throws Exception {
        var passage = hit("a", "The access interval is 17 minutes.");
        var obligations = EvidenceObligations.build("How long is the access interval?", "", List.of());
        String relation = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE",
                "DIRECT_SUPPORT");
        var result = validate("{\"s\":\"PARTIAL\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"UNSUPPORTED\",\"judgments\":[" + relation + "]}]}", obligations,
                List.of(passage));

        assertThat(result.judgments()).singleElement().satisfies(judgment -> {
            assertThat(judgment.accepted()).isFalse();
            assertThat(judgment.supportedNeedIds()).isEmpty();
        });
        assertThat(result.protocolErrorCount()).isPositive();
        assertThat(result.relations()).singleElement().satisfies(value -> {
            assertThat(value.validationStatus()).isEqualTo("REJECTED");
            assertThat(value.validationReason())
                    .isEqualTo("LOGICAL_CONTRADICTION:SUPPORTED_WITH_UNSUPPORTED_NEED_COVERAGE");
        });
    }

    @Test
    void oneExplicitTargetCanHaveSeparateAtomicFactNeeds() {
        var requirements = List.of(
                new ChatRoutingDecision.FactRequirement(List.of("ABC12"), "credential", "validity", "", true),
                new ChatRoutingDecision.FactRequirement(List.of("ABC12"), "credential", "fee", "", true));
        var obligations = EvidenceObligations.build("For ABC12, give validity and fee.",
                "For ABC12, give validity and fee.", List.of(), List.of(), requirements, true);

        assertThat(obligations.needs()).hasSize(2);
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::fact)
                .containsExactly("validity", "fee");
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::target)
                .containsExactly("ABC12", "ABC12");
        assertThat(obligations.needs()).allMatch(need -> !need.completenessRequired());
    }

    @Test
    void targetSpecificFactsDoNotCreateSubjectAttributeCartesianProduct() {
        var requirements = List.of(
                new ChatRoutingDecision.FactRequirement(List.of("ABC12"), "credential", "validity", "", true),
                new ChatRoutingDecision.FactRequirement(List.of("ABC13"), "cabinet", "location", "", true));
        var obligations = EvidenceObligations.build("Compare ABC12 and ABC13.", "Compare ABC12 and ABC13.",
                List.of(), List.of(), requirements, true);

        assertThat(obligations.needs()).hasSize(2);
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::target)
                .containsExactly("ABC12", "ABC13");
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::fact)
                .containsExactly("validity", "location");
    }

    @Test
    void boundedFactPlanTruncationCannotRemainCertifiedComplete() {
        List<ChatRoutingDecision.FactRequirement> requirements = java.util.stream.IntStream.range(0, 9)
                .mapToObj(index -> new ChatRoutingDecision.FactRequirement(List.of("T" + index), "service",
                        "fact-" + index, "", true)).toList();
        ChatRoutingDecision decision = new ChatRoutingDecision(ChatRoute.DOCUMENT, "Compare the facts",
                "Facts requested", null, java.util.Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED,
                false, List.of(), requirements, true);

        assertThat(decision.evidenceRequirements()).hasSize(8);
        assertThat(decision.evidencePlanComplete()).isFalse();
        var obligations = EvidenceObligations.build("Compare T0 through T8.", "Compare the facts", List.of(),
                decision);
        assertThat(obligations.decompositionComplete()).isFalse();
        assertThat(obligations.decompositionSource()).contains("INCOMPLETE");
    }

    @Test
    void ambiguousMultiTargetMappingRequiresWholeQuestionCompleteness() {
        var requirements = List.of(new ChatRoutingDecision.FactRequirement(List.of(), "", "interval", "", true),
                new ChatRoutingDecision.FactRequirement(List.of(), "", "fee", "", true));
        var obligations = EvidenceObligations.build("Compare ABC12 and ABC13.", "Compare ABC12 and ABC13.",
                List.of(), List.of(), requirements, true);

        assertThat(obligations.decompositionComplete()).isFalse();
        assertThat(obligations.needs()).hasSize(3);
        assertThat(obligations.needs().subList(0, 2)).allMatch(need -> !need.completenessRequired()
                && !need.open() && need.independentlyVerifiable());
        assertThat(obligations.needs().get(2)).satisfies(need -> {
            assertThat(need.completenessRequired()).isTrue();
            assertThat(need.open()).isTrue();
        });
        assertThat(obligations.needs().get(2).fact()).isEqualTo("Compare ABC12 and ABC13.");
    }

    @Test
    void rejectsMalformedRelationshipShape() throws Exception {
        var passage = hit("a", "The interval is 29 minutes.");
        var obligations = EvidenceObligations.build("What is the interval?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"judgments\":[{"
                + "\"p\":1,\"relation\":\"SUPPORTED\",\"subject\":\"MATCH\"}]}]}";
        var result = validate(payload, obligations, List.of(passage));
        assertThat(result.covered()).isEmpty();
        assertThat(result.relations()).singleElement().satisfies(value ->
                assertThat(value.validationStatus()).isEqualTo("REJECTED"));
    }

    @Test
    void retainsCrossChunkIdentifierAssociation() throws Exception {
        var subject = new ChunkSearchHit("doc", "v1", "doc.txt", "TEXT", 0,
                "Batch LXQ8102 is described in this record.", 0, 43, List.of(), 1.0);
        var fact = new ChunkSearchHit("doc", "v1", "doc.txt", "TEXT", 1,
                "The interval is 29 minutes.", 44, 72, List.of(), 0.9);
        var passages = List.of(subject, fact);
        var obligations = EvidenceObligations.build("What is the interval for LXQ8102?", "", List.of());
        String payload = "{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\",\"judgments\":["
                + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT") + ","
                + judgment(2, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT")
                + "]}]}";
        var result = validate(payload, obligations, passages);
        assertThat(result.covered()).containsExactly("N1");
    }

    @Test
    void createsSeparateOpenNeedsForIndependentRoutedFacts() throws Exception {
        var obligations = EvidenceObligations.build("Explain this record", "", List.of(),
                List.of("First independent fact", "Second independent fact"));
        assertThat(obligations.needs()).hasSize(2);
        assertThat(obligations.needs()).allMatch(need -> need.open()
                && need.scope() == EvidenceObligations.Scope.OPEN_QUESTION && need.completenessRequired());
    }

    @Test
    void openQuestionCanBecomeCompleteOnlyWithExplicitWholeNeedCompleteness() throws Exception {
        var passage = hit("a", "The issued credential remains valid for 17 minutes.");
        var obligations = EvidenceObligations.build(
                "How long does the issued credential remain valid?", "", List.of());
        assertThat(obligations.needs()).singleElement().satisfies(need -> assertThat(need.open()).isTrue());
        String relation = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE",
                "DIRECT_SUPPORT");
        var result = validate("{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"F\",\"judgments\":[" + relation + "]}]}", obligations, List.of(passage));

        assertThat(result.judgments()).singleElement().satisfies(judgment -> {
            assertThat(judgment.accepted()).isTrue();
            assertThat(judgment.sufficiency()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        });
        assertThat(result.decision().coverageConflict()).isTrue();
        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
    }

    @Test
    void openQuestionSupportWithoutWholeNeedCompletenessCannotBecomeSufficient() throws Exception {
        var passage = hit("a", "One applicable service term is recorded.");
        var obligations = EvidenceObligations.build("Explain the applicable service terms and limits.", "",
                List.of());
        String relation = judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE",
                "DIRECT_SUPPORT");
        var result = validate("{\"s\":\"SUFFICIENT\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"P\",\"judgments\":[" + relation + "]}]}", obligations, List.of(passage));

        assertThat(result.decision().relationCoverageStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(result.decision().partiallySupportedNeedIds()).containsExactly("N1");
    }

    @Test
    void preservesThreeExplicitTargetsAsSeparateNeeds() throws Exception {
        String question;
        try (var input = getClass().getResourceAsStream("evidence-obligations.txt")) {
            question = new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
        var obligations = EvidenceObligations.build(question, question, List.of());
        assertThat(obligations.needs()).hasSize(3);
        assertThat(obligations.needs()).extracting(EvidenceObligations.Need::target)
                .containsExactly("LXQ8102", "LXQ8104", "LXQ8105");
    }

    private StructuredEvidenceReview.Result validate(String payload, EvidenceObligations obligations,
            List<ChunkSearchHit> passages) throws Exception {
        return StructuredEvidenceReview.validate(json.readTree(payload), obligations, passages,
                EvidenceInputPolicy.prepare(obligations.originalQuestion(), passages),
                ChatCompletionClient.CrossDocumentIdentityAssessment.notApplicable());
    }

    private String item(String id, int passage) {
        return "{\"id\":\"" + id + "\",\"v\":\"COMPLETE\",\"judgments\":["
                + judgment(passage, "SUPPORTED", "MATCH", "MATCH", "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT")
                + "]}";
    }

    private String judgment(int passage, String relation, String subject, String object,
            String attribute, String condition, String reason) {
        return "{\"p\":" + passage + ",\"relation\":\"" + relation + "\",\"subject\":\"" + subject
                + "\",\"object\":\"" + object + "\",\"attribute\":\"" + attribute
                + "\",\"condition\":\"" + condition + "\",\"reason\":\"" + reason + "\"}";
    }

    @Test
    void normalizesKnownSubjectReasonMisfiledAsRelationWithoutCreatingSupport() throws Exception {
        var passage = hit("a", "A different explicitly identified entity is described.");
        var obligations = EvidenceObligations.build("What applies to LXQ8102?", "", List.of());
        String payload = "{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"N\","
                + "\"judgments\":[{\"p\":1,\"relation\":\"SUBJECT_MISMATCH\","
                + "\"subject\":\"MISMATCH\",\"object\":\"MATCH\",\"attribute\":\"UNKNOWN\","
                + "\"condition\":\"NOT_APPLICABLE\",\"reason\":\"SUBJECT_MISMATCH\"}]}]}";
        var result = validate(payload, obligations, List.of(passage));

        assertThat(result.protocolErrorCount()).isZero();
        assertThat(result.covered()).isEmpty();
        assertThat(result.relations()).singleElement().satisfies(value -> {
            assertThat(value.relation()).isEqualTo("SUBJECT_MISMATCH");
            assertThat(value.validationReason()).isEqualTo("PROTOCOL_NORMALIZED:SUBJECT_MISMATCH");
            assertThat(value.validationStatus()).isEqualTo("REJECTED");
            assertThat(value.errorField()).isEqualTo("relation");
        });
    }

    @Test
    void doesNotNormalizeReasonWhenItsDimensionContradicts() throws Exception {
        var passage = hit("a", "The interval is 29 minutes.");
        var obligations = EvidenceObligations.build("What is the interval for LXQ8102?", "", List.of());
        String payload = "{\"s\":\"INSUFFICIENT\",\"items\":[{\"id\":\"N1\",\"v\":\"N\","
                + "\"judgments\":[{\"p\":1,\"relation\":\"SUBJECT_MISMATCH\","
                + "\"subject\":\"MATCH\",\"object\":\"MATCH\",\"attribute\":\"UNKNOWN\","
                + "\"condition\":\"NOT_APPLICABLE\",\"reason\":\"SUBJECT_MISMATCH\"}]}]}";
        var result = validate(payload, obligations, List.of(passage));

        assertThat(result.protocolErrorCount()).isEqualTo(1);
        assertThat(result.covered()).isEmpty();
        assertThat(result.relations().get(0).validationReason()).isEqualTo("INVALID_ENUM:relation");
    }

    @Test
    void completeRootSuggestionIsOnlyAnAliasAndJavaStillComputesFullCoverage() throws Exception {
        var passages = List.of(hit("a", "LXQ8102 interval is 29 minutes."));
        var requirement = new ChatRoutingDecision.FactRequirement(List.of("LXQ8102"), "interval", "interval",
                "", true);
        var route = new ChatRoutingDecision(ChatRoute.DOCUMENT, "What is LXQ8102 interval?", "Fact", null,
                java.util.Map.of(), true, KnowledgeBaseSearchIntent.REQUIRED, false, List.of(),
                List.of(requirement), true);
        var obligations = EvidenceObligations.build("What is LXQ8102 interval?", "What is LXQ8102 interval?",
                List.of(), route);
        String payload = "{\"s\":\"COMPLETE\",\"items\":[{\"id\":\"N1\",\"v\":\"COMPLETE\","
                + "\"judgments\":[" + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH",
                        "NOT_APPLICABLE", "DIRECT_SUPPORT") + "]}]}";
        var result = validate(payload, obligations, passages);

        assertThat(result.modelStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
        assertThat(result.covered()).containsExactly("N1");
    }

    @Test
    void completeRootSuggestionDoesNotUpgradePartialNeedCoverage() throws Exception {
        var passages = List.of(hit("a", "LXQ8102 interval is 29 minutes."));
        var obligations = EvidenceObligations.build("Compare LXQ8102 and LXQ8104 intervals.", "", List.of(),
                List.of("interval"));
        String payload = "{\"s\":\"COMPLETE\",\"items\":[{\"id\":\"N1\",\"v\":\"PARTIAL\","
                + "\"judgments\":[" + judgment(1, "SUPPORTED", "MATCH", "MATCH", "MATCH",
                        "NOT_APPLICABLE", "DIRECT_SUPPORT") + "]}]}";
        var result = validate(payload, obligations, passages);

        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.PARTIAL);
        assertThat(result.decision().reason()).isNotEqualTo("NO_VALIDATED_SUPPORT");
    }

    @Test
    void unknownOptionalRootSuggestionDoesNotOverrideClosedValidRelations() throws Exception {
        var passage = hit("a", "LXQ8102 interval is 29 minutes.");
        var obligations = EvidenceObligations.build("What is the interval for LXQ8102?", "", List.of(),
                List.of("interval"));
        String payload = "{\"s\":\"UNRECOGNIZED_STATUS\",\"items\":[{\"id\":\"N1\","
                + "\"v\":\"COMPLETE\",\"judgments\":[" + judgment(1, "SUPPORTED", "MATCH", "MATCH",
                        "MATCH", "NOT_APPLICABLE", "DIRECT_SUPPORT") + "]}]}";
        var result = validate(payload, obligations, List.of(passage));

        assertThat(result.modelStatus()).isNull();
        assertThat(result.protocolErrorCount()).isZero();
        assertThat(result.decision().finalEvidenceStatus()).isEqualTo(EvidenceSufficiency.SUFFICIENT);
    }
}
