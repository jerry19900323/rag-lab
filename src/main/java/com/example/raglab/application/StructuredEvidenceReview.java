package com.example.raglab.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Validates model-assessed need-to-passage relationships against the submitted candidate set. */
final class StructuredEvidenceReview {
    record Result(List<ChatCompletionClient.SourceJudgment> judgments, List<String> covered,
            List<String> missing, EvidenceSufficiency modelStatus,
            List<EvidenceRelationJudgment> relations, EvidenceCoverageDecision.Decision decision,
            int protocolErrorCount, String rawSuggestion, boolean suggestionValid,
            String suggestionNormalization) {}

    private static final Set<String> RELATIONS = enumNames(EvidenceReviewProtocol.Relation.class);
    private static final Set<String> SUBJECT_OBJECT = enumNames(EvidenceReviewProtocol.EntityStatus.class);
    private static final Set<String> ATTRIBUTES = enumNames(EvidenceReviewProtocol.AttributeStatus.class);
    private static final Set<String> CONDITIONS = enumNames(EvidenceReviewProtocol.ConditionStatus.class);
    private static final Set<String> REASONS = enumNames(EvidenceReviewProtocol.Reason.class);

    private StructuredEvidenceReview() {}

    static Result validate(JsonNode root, EvidenceObligations obligations, List<ChunkSearchHit> candidates,
            EvidenceInputPolicy.Plan input, ChatCompletionClient.CrossDocumentIdentityAssessment identity) {
        root = expandCompactProtocol(root);
        if (!root.isObject() || !root.path("items").isArray())
            throw new EvidenceReviewProtocolException("Evidence assessment returned an invalid item list");
        JsonNode suggestedNode = root.get("s");
        String rawSuggestion = suggestedNode != null && suggestedNode.isTextual()
                ? suggestedNode.asText() : null;
        SuggestionParse suggestionParse = parseStatus(rawSuggestion);
        EvidenceSufficiency suggested = suggestionParse.status();
        Map<String, EvidenceObligations.Need> needs = new LinkedHashMap<>();
        obligations.needs().forEach(need -> needs.put(need.id(), need));
        Map<String, Integer> itemCounts = new HashMap<>();
        root.path("items").forEach(item -> itemCounts.merge(item.path("id").asText(""), 1, Integer::sum));
        Map<String, String> needCoverage = new LinkedHashMap<>();
        int protocolErrorCount = (int) itemCounts.values().stream().filter(count -> count != 1).count();
        for (JsonNode item : root.path("items"))
            if (!needs.containsKey(item.path("id").asText(""))) protocolErrorCount++;
        for (String needId : needs.keySet())
            if (itemCounts.getOrDefault(needId, 0) == 0) protocolErrorCount++;
        for (JsonNode item : root.path("items")) {
            String needId = item.path("id").asText("");
            if (!needs.containsKey(needId) || itemCounts.getOrDefault(needId, 0) != 1) continue;
            JsonNode value = item.get("v");
            if (value == null || !value.isTextual()) {
                needCoverage.put(needId, EvidenceReviewProtocol.NeedCoverage.UNKNOWN.name());
                protocolErrorCount++;
                continue;
            }
            String decoded = EvidenceReviewProtocol.decode(EvidenceReviewProtocol.NeedCoverage.class,
                    value.asText());
            needCoverage.put(needId, decoded == null
                    ? EvidenceReviewProtocol.NeedCoverage.INVALID.name() : decoded);
            if (decoded == null) protocolErrorCount++;
        }
        Map<Integer, Set<String>> supportedByCandidate = new HashMap<>();
        Map<Integer, Set<String>> uncertainByCandidate = new HashMap<>();
        Set<Integer> modelSelected = new HashSet<>();
        Map<Integer, String> rejection = new HashMap<>();
        Set<String> covered = new LinkedHashSet<>();
        List<EvidenceRelationJudgment> relationTrace = new ArrayList<>();
        Map<String, Set<String>> pairSignatures = new HashMap<>();
        Set<String> processedPairs = new HashSet<>();
        for (JsonNode item : root.path("items")) {
            String needId = item.path("id").asText("");
            if (!needs.containsKey(needId) || itemCounts.getOrDefault(needId, 0) != 1) continue;
            JsonNode judgments = item.path("judgments");
            if (!judgments.isArray()) {
                protocolErrorCount++;
                collectLegacyAsUncertain(item, needId, candidates, uncertainByCandidate, modelSelected,
                        relationTrace);
                continue;
            }
            for (JsonNode judgment : judgments) {
                int passage = judgment.path("p").canConvertToInt() ? judgment.path("p").asInt() : -1;
                String pair = needId + ":" + passage;
                pairSignatures.computeIfAbsent(pair, ignored -> new LinkedHashSet<>())
                        .add(judgmentSignature(judgment));
            }
        }

        for (JsonNode item : root.path("items")) {
            String needId = item.path("id").asText("");
            EvidenceObligations.Need need = needs.get(needId);
            if (need == null || itemCounts.getOrDefault(needId, 0) != 1) continue;
            JsonNode judgments = item.path("judgments");
            if (!judgments.isArray()) continue;
            for (JsonNode judgment : judgments) {
                int oneBased = judgment.path("p").canConvertToInt() ? judgment.path("p").asInt() : -1;
                if (oneBased < 1 || oneBased > candidates.size()) {
                    relationTrace.add(invalidRelation(needId, oneBased, "INVALID_REFERENCE"));
                    protocolErrorCount++;
                    continue;
                }
                int index = oneBased - 1;
                modelSelected.add(index);
                String pair = needId + ":" + oneBased;
                Set<String> signatures = pairSignatures.getOrDefault(pair, Set.of());
                if (signatures.size() > 1) {
                    rejection.put(index, "DUPLICATE_RELATION_CONFLICT");
                    relationTrace.add(invalidRelation(needId, oneBased, "DUPLICATE_RELATION_CONFLICT"));
                    protocolErrorCount++;
                    continue;
                }
                if (!processedPairs.add(pair)) {
                    relationTrace.add(new EvidenceRelationJudgment(needId, oneBased, "DUPLICATE_IGNORED",
                            "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", "OTHER", "DEDUPLICATED",
                            "EXACT_DUPLICATE_IGNORED"));
                    continue;
                }
                ParsedField relationField = parseField(judgment, "relation", RELATIONS);
                ParsedField subjectField = parseField(judgment, "subject", SUBJECT_OBJECT);
                ParsedField objectField = parseField(judgment, "object", SUBJECT_OBJECT);
                ParsedField attributeField = parseField(judgment, "attribute", ATTRIBUTES);
                ParsedField conditionField = parseField(judgment, "condition", CONDITIONS);
                ParsedField reasonField = parseField(judgment, "reason", REASONS);
                List<ParsedField> fields = List.of(relationField, subjectField, objectField,
                        attributeField, conditionField, reasonField);
                ParsedField invalidField = fields.stream().filter(field -> field.errorType() != null)
                        .findFirst().orElse(null);
                String relation = relationField.value();
                String subject = subjectField.value();
                String object = objectField.value();
                String attribute = attributeField.value();
                String condition = conditionField.value();
                String reason = reasonField.value();
                String normalizedFrom = null;
                if (invalidField == relationField && reasonField.errorType() == null
                        && subjectField.errorType() == null && objectField.errorType() == null
                        && attributeField.errorType() == null && conditionField.errorType() == null) {
                    String safeRelation = safeUnsupportedRelation(relationField.invalidValue(), reason,
                            subject, object, attribute, condition);
                    if (safeRelation != null) {
                        normalizedFrom = relationField.invalidValue();
                        relation = safeRelation;
                        invalidField = null;
                    }
                }
                String validation = invalidField == null
                        ? validateRelationship(need, candidates.get(index), input.fragments().get(index),
                                obligations, relation, subject, object, attribute, condition, reason)
                        : invalidField.errorType() + ":" + invalidField.name();
                String conditionAlias = conditionField.normalizedFrom() == null ? null
                        : "condition:" + conditionField.normalizedFrom() + "->" + condition;
                String validationReason = normalizedFrom != null ? "PROTOCOL_NORMALIZED:" + normalizedFrom
                        : conditionAlias != null ? "PROTOCOL_NORMALIZED:" + conditionAlias + ";" + validation
                        : validation.startsWith("ACCEPTED") ? "VALID_RELATION"
                        : validation.startsWith("UNCERTAIN") ? "RELATION_UNCERTAIN" : validation;
                if (validation.startsWith("LOGICAL_CONTRADICTION") || validation.startsWith("INVALID_ENUM")
                        || validation.startsWith("MISSING_REQUIRED_FIELD")
                        || validation.startsWith("INVALID_FIELD_TYPE")) protocolErrorCount++;
                String effectiveRelation = normalizedFrom != null ? normalizedFrom
                        : relation == null ? "INVALID" : relation;
                relationTrace.add(new EvidenceRelationJudgment(needId, oneBased, effectiveRelation, subject,
                        object, attribute, condition, reason, validation.startsWith("ACCEPTED")
                                ? "ACCEPTED" : validation.startsWith("UNCERTAIN") ? "UNCERTAIN" : "REJECTED",
                        validationReason, normalizedFrom != null ? "relation"
                                : invalidField == null ? null : invalidField.name(),
                        normalizedFrom != null ? "INVALID_ENUM_NORMALIZED"
                                : invalidField == null ? null : invalidField.errorType(),
                        normalizedFrom != null ? normalizedFrom
                                : invalidField == null ? null : invalidField.invalidValue(), 1,
                        subjectAssessment(need, candidates.get(index), obligations)));
                if (validation.startsWith("ACCEPTED")) {
                    supportedByCandidate.computeIfAbsent(index, ignored -> new LinkedHashSet<>()).add(needId);
                } else if (validation.startsWith("UNCERTAIN")) {
                    uncertainByCandidate.computeIfAbsent(index, ignored -> new LinkedHashSet<>()).add(needId);
                } else {
                    rejection.put(index, validationReason);
                }
            }
        }

        for (var candidateSupport : supportedByCandidate.entrySet()) {
            int candidateIndex = candidateSupport.getKey();
            for (String needId : List.copyOf(candidateSupport.getValue())) {
                if (EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED.name().equals(needCoverage.get(needId))) {
                    candidateSupport.getValue().remove(needId);
                    rejection.put(candidateIndex, "LOGICAL_CONTRADICTION:SUPPORTED_WITH_UNSUPPORTED_NEED_COVERAGE");
                    protocolErrorCount++;
                    for (int traceIndex = 0; traceIndex < relationTrace.size(); traceIndex++) {
                        EvidenceRelationJudgment relation = relationTrace.get(traceIndex);
                        if (relation.needId().equals(needId) && relation.passageIndex() == candidateIndex + 1
                                && "ACCEPTED".equals(relation.validationStatus())) {
                            relationTrace.set(traceIndex, new EvidenceRelationJudgment(relation.needId(),
                                    relation.passageIndex(), relation.relation(), relation.subject(),
                                    relation.object(), relation.attribute(), relation.condition(), relation.reason(),
                                    "REJECTED", "LOGICAL_CONTRADICTION:SUPPORTED_WITH_UNSUPPORTED_NEED_COVERAGE",
                                    relation.errorField(), relation.errorType(), relation.invalidValue(),
                                    relation.reviewRound(), relation.subjectAssessment()));
                        }
                    }
                }
            }
        }
        supportedByCandidate.values().forEach(covered::addAll);
        List<ChatCompletionClient.SourceJudgment> results = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            int oneBasedIndex = index + 1;
            Set<String> supported = supportedByCandidate.getOrDefault(index, Set.of());
            Set<String> uncertain = new LinkedHashSet<>(uncertainByCandidate.getOrDefault(index, Set.of()));
            uncertain.removeAll(supported);
            String reason = !supported.isEmpty() ? "Model relation passed Java validation"
                    : !uncertain.isEmpty() ? "Model marked passage as uncertain evidence"
                    : rejection.getOrDefault(index, modelSelected.contains(index)
                            ? "Passage rejected by relation validation" : "Model did not select passage");
            results.add(new ChatCompletionClient.SourceJudgment(candidates.get(index), !supported.isEmpty(),
                    reason, EvidenceSufficiency.INSUFFICIENT, identity, modelSelected.contains(index), false,
                    List.copyOf(supported), true, suggested, List.copyOf(uncertain), relationTrace.stream()
                            .filter(value -> value.passageIndex() == oneBasedIndex).toList(), needCoverage));
        }
        EvidenceCoverageDecision.Decision decision = EvidenceCoverageDecision.calculate(obligations, results);
        List<ChatCompletionClient.SourceJudgment> finalJudgments = results.stream().map(value ->
                new ChatCompletionClient.SourceJudgment(value.hit(), value.accepted(), value.reason(),
                        decision.finalEvidenceStatus(), value.identityAssessment(), value.modelSelected(),
                        value.recovered(), value.supportedNeedIds(), value.structured(), value.modelSufficiency(),
                        value.uncertainNeedIds(), value.relationJudgments(), value.needCoverage())).toList();
        return new Result(List.copyOf(finalJudgments), decision.supportedNeedIds(), decision.uncoveredNeedIds(),
                suggested, List.copyOf(relationTrace), decision, protocolErrorCount, rawSuggestion,
                suggestionParse.valid(), suggestionParse.normalization());
    }

    private static String judgmentSignature(JsonNode judgment) {
        return List.of("p", "relation", "r", "subject", "s", "object", "o", "attribute", "a",
                "condition", "c", "reason", "x").stream().map(key -> key + "="
                        + (judgment.has(key) ? judgment.get(key).toString() : "<missing>"))
                .collect(java.util.stream.Collectors.joining("|"));
    }

    private static JsonNode expandCompactProtocol(JsonNode source) {
        if (!(source instanceof ObjectNode root) || !(root.path("items") instanceof ArrayNode items)) return source;
        ObjectNode expanded = root.deepCopy();
        ArrayNode expandedItems = JSON_ARRAY_FACTORY.arrayNode();
        for (int itemIndex = 0; itemIndex < items.size(); itemIndex++) {
            JsonNode itemNode = items.get(itemIndex);
            if (!(itemNode instanceof ObjectNode item) || !(item.path("j") instanceof ArrayNode compactJudgments)) {
                expandedItems.add(itemNode.deepCopy());
                continue;
            }
            ObjectNode expandedItem = item.deepCopy();
            ArrayNode judgments = JSON_ARRAY_FACTORY.arrayNode();
            for (JsonNode compactNode : compactJudgments) {
                if (!(compactNode instanceof ObjectNode compact)) {
                    judgments.add(compactNode.deepCopy());
                    continue;
                }
                ObjectNode judgment = JSON_OBJECT_FACTORY.objectNode();
                copyIfPresent(compact, judgment, "p", "p");
                copyDecoded(compact, judgment, "r", "relation", EvidenceReviewProtocol.Relation.class);
                copyDecoded(compact, judgment, "s", "subject", EvidenceReviewProtocol.EntityStatus.class);
                copyDecoded(compact, judgment, "o", "object", EvidenceReviewProtocol.EntityStatus.class);
                copyDecoded(compact, judgment, "a", "attribute", EvidenceReviewProtocol.AttributeStatus.class);
                copyDecoded(compact, judgment, "c", "condition", EvidenceReviewProtocol.ConditionStatus.class);
                copyDecoded(compact, judgment, "x", "reason", EvidenceReviewProtocol.Reason.class);
                judgments.add(judgment);
            }
            expandedItem.set("judgments", judgments);
            expandedItem.remove("j");
            expandedItems.add(expandedItem);
        }
        expanded.set("items", expandedItems);
        return expanded;
    }

    private static final tools.jackson.databind.node.JsonNodeFactory JSON_ARRAY_FACTORY =
            tools.jackson.databind.node.JsonNodeFactory.instance;
    private static final tools.jackson.databind.node.JsonNodeFactory JSON_OBJECT_FACTORY =
            tools.jackson.databind.node.JsonNodeFactory.instance;

    private static void copyIfPresent(ObjectNode source, ObjectNode target, String from, String to) {
        if (source.has(from)) target.set(to, source.get(from).deepCopy());
    }

    private static void copyDecoded(ObjectNode source, ObjectNode target, String from, String to,
            Class<? extends Enum<?>> category) {
        if (!source.has(from)) return;
        JsonNode value = source.get(from);
        if (!value.isTextual()) {
            target.set(to, value.deepCopy());
            return;
        }
        String decoded = EvidenceReviewProtocol.decode(category, value.asText());
        target.put(to, decoded == null ? value.asText() : decoded);
    }

    private static void collectLegacyAsUncertain(JsonNode item, String needId, List<ChunkSearchHit> candidates,
            Map<Integer, Set<String>> uncertain, Set<Integer> selected,
            List<EvidenceRelationJudgment> trace) {
        JsonNode refs = item.path("uncertain");
        if (!refs.isArray() || refs.isEmpty()) refs = item.path("supported");
        if (!refs.isArray() || refs.isEmpty()) refs = item.path("supports");
        if (!refs.isArray()) return;
        for (JsonNode node : refs) {
            int oneBased = node.isObject() ? node.path("p").asInt(-1) : node.asInt(-1);
            if (oneBased < 1 || oneBased > candidates.size()) continue;
            int index = oneBased - 1;
            selected.add(index);
            uncertain.computeIfAbsent(index, ignored -> new LinkedHashSet<>()).add(needId);
            trace.add(new EvidenceRelationJudgment(needId, oneBased, "LEGACY_UNCERTAIN", "UNKNOWN", "UNKNOWN",
                    "UNKNOWN", "UNKNOWN", "OTHER", "UNCERTAIN", "LEGACY_PROTOCOL_UNVERIFIED"));
        }
    }

    private static String validateRelationship(EvidenceObligations.Need need, ChunkSearchHit hit,
            EvidenceInputPolicy.Fragment fragment, EvidenceObligations obligations, String relation,
            String subject, String object, String attribute, String condition, String reason) {
        String dimensionConflict = dimensionReasonConflict(subject, object, attribute, condition, reason);
        if (dimensionConflict != null) return "LOGICAL_CONTRADICTION:" + dimensionConflict;
        String hardConflict = confirmedConflict(need, hit, fragment, obligations);
        if (hardConflict != null) return hardConflict;
        if (relation.equals("SUPPORTED")) {
            if (reason.equals("CONTRADICTS_USER_PREMISE"))
                return "LOGICAL_CONTRADICTION:RELATION_REASON";
            if (reason.equals("ATTRIBUTE_MISMATCH") && attribute.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:ATTRIBUTE_MISMATCH";
            if (reason.equals("ATTRIBUTE_MISSING") && attribute.equals("MISSING"))
                return "LOGICAL_CONTRADICTION:ATTRIBUTE_MISSING";
            if (reason.equals("SUBJECT_MISMATCH") && subject.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:SUBJECT_MISMATCH";
            if (reason.equals("OBJECT_MISMATCH") && object.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:OBJECT_MISMATCH";
            if (reason.equals("CONDITION_MISMATCH") && condition.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:CONDITION_MISMATCH";
            if (reason.equals("SUBJECT_MISMATCH") && !subject.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:SUBJECT_REASON";
            if (reason.equals("OBJECT_MISMATCH") && !object.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:OBJECT_REASON";
            if (reason.equals("ATTRIBUTE_MISMATCH") && !attribute.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:ATTRIBUTE_REASON";
            if (reason.equals("ATTRIBUTE_MISSING") && !attribute.equals("MISSING"))
                return "LOGICAL_CONTRADICTION:ATTRIBUTE_MISSING_REASON";
            if (reason.equals("CONDITION_MISMATCH") && !condition.equals("MISMATCH"))
                return "LOGICAL_CONTRADICTION:CONDITION_REASON";
            if (reason.equals("OBJECT_MISMATCH") || reason.equals("SUBJECT_MISMATCH")
                    || reason.equals("ATTRIBUTE_MISMATCH") || reason.equals("ATTRIBUTE_MISSING")
                    || reason.equals("CONDITION_MISMATCH") || reason.equals("IDENTIFIER_MISMATCH")
                    || reason.equals("VERSION_MISMATCH"))
                return "LOGICAL_CONTRADICTION:SUPPORTED_WITH_CONFLICT_REASON";
            if (subject.equals("MISMATCH")) return "LOGICAL_CONTRADICTION:SUBJECT_MISMATCH";
            if (object.equals("MISMATCH")) return "LOGICAL_CONTRADICTION:OBJECT_MISMATCH";
            if (attribute.equals("MISMATCH")) return "LOGICAL_CONTRADICTION:ATTRIBUTE_MISMATCH";
            if (attribute.equals("MISSING")) return "LOGICAL_CONTRADICTION:ATTRIBUTE_MISSING";
            if (condition.equals("MISMATCH")) return "LOGICAL_CONTRADICTION:CONDITION_MISMATCH";
            if (subject.equals("UNKNOWN") || object.equals("UNKNOWN") || attribute.equals("UNKNOWN")
                    || condition.equals("UNKNOWN")) return "UNCERTAIN_INCOMPLETE_DIMENSIONS";
            return "ACCEPTED_SUPPORTED";
        }
        if (relation.equals("IRRELEVANT") || relation.equals("RELATED_UNSUPPORTED"))
            return "REJECTED_" + relation;
        if (relation.equals("UNCERTAIN")) return "UNCERTAIN_RELATION";
        if (subject.equals("MISMATCH")) return "REJECTED_SUBJECT_MISMATCH";
        if (object.equals("MISMATCH")) return "REJECTED_OBJECT_MISMATCH";
        if (attribute.equals("MISMATCH") || attribute.equals("MISSING")) return "REJECTED_ATTRIBUTE_" + attribute;
        if (condition.equals("MISMATCH")) return "REJECTED_CONDITION_MISMATCH";
        if (relation.equals("CONTRADICTED")) {
            if (!reason.equals("CONTRADICTS_USER_PREMISE")) return "REJECTED_INVALID_CONTRADICTION_REASON";
            if (subject.equals("UNKNOWN") || object.equals("UNKNOWN") || attribute.equals("UNKNOWN")
                    || condition.equals("UNKNOWN")) return "UNCERTAIN_CONTRADICTION_SCOPE";
            return "ACCEPTED_CORRECTIVE_EVIDENCE";
        }
        if (!relation.equals("SUPPORTED")) return "INVALID_RELATION";
        return "INVALID_RELATION";
    }

    private static String dimensionReasonConflict(String subject, String object, String attribute,
            String condition, String reason) {
        if (reason.equals("SUBJECT_MISMATCH") && !subject.equals("MISMATCH"))
            return "SUBJECT_REASON_CONFLICT";
        if (reason.equals("OBJECT_MISMATCH") && !object.equals("MISMATCH"))
            return "OBJECT_REASON_CONFLICT";
        if (reason.equals("ATTRIBUTE_MISMATCH") && !attribute.equals("MISMATCH"))
            return "ATTRIBUTE_REASON_CONFLICT";
        if (reason.equals("ATTRIBUTE_MISSING") && !attribute.equals("MISSING"))
            return "ATTRIBUTE_MISSING_REASON_CONFLICT";
        if (reason.equals("CONDITION_MISMATCH") && !condition.equals("MISMATCH"))
            return "CONDITION_REASON_CONFLICT";
        return null;
    }

    private static String safeUnsupportedRelation(String invalidRelation, String reason,
            String subject, String object, String attribute, String condition) {
        if (invalidRelation == null || !invalidRelation.equals(reason)) return null;
        return switch (reason) {
            case "SUBJECT_MISMATCH" -> "MISMATCH".equals(subject) ? "IRRELEVANT" : null;
            case "OBJECT_MISMATCH" -> "MISMATCH".equals(object) ? "IRRELEVANT" : null;
            case "ATTRIBUTE_MISSING" -> "MISSING".equals(attribute) ? "RELATED_UNSUPPORTED" : null;
            case "ATTRIBUTE_MISMATCH" -> "MISMATCH".equals(attribute) ? "RELATED_UNSUPPORTED" : null;
            case "CONDITION_MISMATCH" -> "MISMATCH".equals(condition) ? "RELATED_UNSUPPORTED" : null;
            default -> null;
        };
    }

    private record ParsedField(String name, String value, String errorType, String invalidValue,
            String normalizedFrom) {}

    private static ParsedField parseField(JsonNode node, String field, Set<String> allowed) {
        JsonNode value = node.get(field);
        if (value == null) return new ParsedField(field, null, "MISSING_REQUIRED_FIELD", null, null);
        if (!value.isTextual()) return new ParsedField(field, null,
                "INVALID_FIELD_TYPE_" + jsonType(value), null, null);
        String raw = value.asText();
        String normalized = raw.toUpperCase(Locale.ROOT);
        if (allowed.contains(normalized)) return new ParsedField(field, normalized, null, null, null);
        String alias = EvidenceReviewProtocol.normalizeKnownFieldAlias(field, normalized);
        if (alias != null && allowed.contains(alias))
            return new ParsedField(field, alias, null, null, normalized);
        return new ParsedField(field, null, "INVALID_ENUM", safeEnumDiagnostic(raw), null);
    }

    private static String jsonType(JsonNode value) {
        if (value.isNull()) return "NULL";
        if (value.isNumber()) return "NUMBER";
        if (value.isBoolean()) return "BOOLEAN";
        if (value.isArray()) return "ARRAY";
        if (value.isObject()) return "OBJECT";
        return "OTHER";
    }

    private static String safeEnumDiagnostic(String value) {
        String sanitized = value.replaceAll("[^A-Za-z0-9_-]", "_");
        return sanitized.length() > 48 ? sanitized.substring(0, 48) : sanitized;
    }

    private static Set<String> enumNames(Class<? extends Enum<?>> type) {
        return java.util.Arrays.stream(type.getEnumConstants()).map(Enum::name)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static EvidenceRelationJudgment invalidRelation(String needId, int passage, String reason) {
        return new EvidenceRelationJudgment(needId, passage, "INVALID", "UNKNOWN", "UNKNOWN", "UNKNOWN",
                "UNKNOWN", "OTHER", "REJECTED", reason);
    }

    private static String confirmedConflict(EvidenceObligations.Need need, ChunkSearchHit hit,
            EvidenceInputPolicy.Fragment fragment, EvidenceObligations obligations) {
        if (fragment.association() == EvidenceInputPolicy.Association.CONFLICT)
            return "CONFIRMED_TARGET_IDENTIFIER_CONFLICT";
        if (EvidenceInputPolicy.identifiers(need.target()).contains(need.target())
                && !EvidenceObligations.containsName(hit.content(), need.target())) {
            boolean differentRequestedTarget = obligations.needs().stream().map(EvidenceObligations.Need::target)
                    .filter(target -> !target.isBlank() && !target.equals(need.target()))
                    .filter(target -> EvidenceInputPolicy.identifiers(target).contains(target))
                    .anyMatch(target -> EvidenceObligations.containsName(hit.content(), target));
            String targetFamily = need.target().replaceFirst("[0-9].*$", "");
            boolean differentSameFamilyIdentifier = !targetFamily.isEmpty()
                    && EvidenceInputPolicy.identifiers(hit.content()).stream()
                            .anyMatch(identifier -> !identifier.equals(need.target())
                                    && identifier.replaceFirst("[0-9].*$", "").equals(targetFamily));
            if (differentRequestedTarget || differentSameFamilyIdentifier)
                return "CONFIRMED_DIFFERENT_TARGET";
        }
        SubjectRelationResolver.Assessment subject = SubjectRelationResolver.compare(need,
                obligations.documentSubjects().getOrDefault(hit.documentId(), List.of()));
        return subject.status() == SubjectRelationResolver.Status.MISMATCH
                ? "CONFIRMED_SUBJECT_METADATA_CONFLICT" : null;
    }

    private static Map<String, Object> subjectAssessment(EvidenceObligations.Need need, ChunkSearchHit hit,
            EvidenceObligations obligations) {
        SubjectRelationResolver.Assessment result = SubjectRelationResolver.compare(need,
                obligations.documentSubjects().getOrDefault(hit.documentId(), List.of()));
        return Map.of("subjectComparisonStatus", result.status().name(),
                "subjectComparable", result.comparable(), "comparisonRuleId", result.ruleId(),
                "expectedSubjectSource", result.expectedSource(),
                "candidateSubjectSource", result.candidateSource(),
                "expectedSubjectType", result.expectedType(), "candidateSubjectType", result.candidateType(),
                "conflictConfirmed", result.status() == SubjectRelationResolver.Status.MISMATCH,
                "comparisonReason", result.reason());
    }

    private record SuggestionParse(EvidenceSufficiency status, boolean valid, String normalization) {}

    private static SuggestionParse parseStatus(String value) {
        if (value == null || value.isBlank()) return new SuggestionParse(null, false, "MISSING_OR_NON_TEXT");
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if ("COMPLETE".equals(normalized))
            return new SuggestionParse(EvidenceSufficiency.SUFFICIENT, true, "COMPLETE_TO_SUFFICIENT");
        try {
            return new SuggestionParse(EvidenceSufficiency.valueOf(normalized), true, null);
        } catch (IllegalArgumentException failure) {
            return new SuggestionParse(null, false, "UNKNOWN_ENUM");
        }
    }
}
