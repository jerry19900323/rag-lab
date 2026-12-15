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

/** Maps model evidence references to authorized original passages and computes target coverage. */
final class StructuredEvidenceReview {
    record Result(List<ChatCompletionClient.SourceJudgment> judgments, List<String> covered,
            List<String> missing, EvidenceSufficiency modelStatus) {}

    private StructuredEvidenceReview() {}

    static Result validate(JsonNode root, EvidenceObligations obligations, List<ChunkSearchHit> candidates,
            EvidenceInputPolicy.Plan input, ChatCompletionClient.CrossDocumentIdentityAssessment identity) {
        if (!root.isObject() || !root.path("items").isArray())
            throw new ChatCompletionException("Evidence assessment returned an invalid item list");
        EvidenceSufficiency suggested = parseStatus(root.path("s").asText("INSUFFICIENT"));
        Map<String, EvidenceObligations.Need> needs = new LinkedHashMap<>();
        obligations.needs().forEach(need -> needs.put(need.id(), need));
        Map<String, Integer> itemCounts = new HashMap<>();
        root.path("items").forEach(item -> itemCounts.merge(item.path("id").asText(""), 1, Integer::sum));
        Map<Integer, Set<String>> supportedByCandidate = new HashMap<>();
        Map<Integer, Set<String>> uncertainByCandidate = new HashMap<>();
        Set<Integer> modelSelected = new HashSet<>();
        Map<Integer, String> rejection = new HashMap<>();
        Set<String> covered = new LinkedHashSet<>();

        for (JsonNode item : root.path("items")) {
            String needId = item.path("id").asText("");
            EvidenceObligations.Need need = needs.get(needId);
            if (need == null || itemCounts.getOrDefault(needId, 0) != 1) continue;
            JsonNode supported = item.path("supported");
            if (!supported.isArray() && "SUPPORTED".equalsIgnoreCase(item.path("status").asText()))
                supported = item.path("supports");
            collectReferences(supported, need, needId, candidates, input,
                    obligations, supportedByCandidate, modelSelected, rejection);
            JsonNode uncertain = item.path("uncertain");
            if (!uncertain.isArray() && "UNCERTAIN".equalsIgnoreCase(item.path("status").asText()))
                uncertain = item.path("supports");
            collectReferences(uncertain, need, needId, candidates, input,
                    obligations, uncertainByCandidate, modelSelected, rejection);
        }

        supportedByCandidate.values().forEach(covered::addAll);
        List<String> missing = obligations.needs().stream().map(EvidenceObligations.Need::id)
                .filter(id -> !covered.contains(id)).toList();
        boolean hasUncertain = uncertainByCandidate.values().stream().anyMatch(values -> !values.isEmpty());
        boolean open = obligations.needs().stream().anyMatch(EvidenceObligations.Need::open);
        EvidenceSufficiency status = covered.isEmpty()
                ? hasUncertain ? EvidenceSufficiency.PARTIAL : EvidenceSufficiency.INSUFFICIENT
                : missing.isEmpty() ? open ? suggested : EvidenceSufficiency.SUFFICIENT
                        : EvidenceSufficiency.PARTIAL;

        List<ChatCompletionClient.SourceJudgment> judgments = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            Set<String> supported = supportedByCandidate.getOrDefault(index, Set.of());
            Set<String> uncertain = new LinkedHashSet<>(uncertainByCandidate.getOrDefault(index, Set.of()));
            uncertain.removeAll(supported);
            String reason = !supported.isEmpty() ? "Model marked passage as supporting evidence"
                    : !uncertain.isEmpty() ? "Model marked passage as uncertain evidence"
                    : rejection.getOrDefault(index, modelSelected.contains(index)
                            ? "Passage rejected by source constraints" : "Model did not select passage");
            judgments.add(new ChatCompletionClient.SourceJudgment(candidates.get(index), !supported.isEmpty(),
                    reason, status, identity, modelSelected.contains(index), false, List.copyOf(supported), true,
                    suggested, List.copyOf(uncertain)));
        }
        return new Result(List.copyOf(judgments), List.copyOf(covered), missing, suggested);
    }

    private static void collectReferences(JsonNode references, EvidenceObligations.Need need, String needId,
            List<ChunkSearchHit> candidates, EvidenceInputPolicy.Plan input,
            EvidenceObligations obligations, Map<Integer, Set<String>> destination,
            Set<Integer> modelSelected, Map<Integer, String> rejection) {
        if (!references.isArray()) return;
        for (JsonNode reference : references) {
            JsonNode referenceIndex = reference.isObject() ? reference.path("p") : reference;
            if (!referenceIndex.canConvertToInt()) continue;
            int oneBased = referenceIndex.asInt();
            if (oneBased < 1 || oneBased > candidates.size()) continue;
            int index = oneBased - 1;
            modelSelected.add(index);
            String conflict = confirmedConflict(need, candidates.get(index), input.fragments().get(index),
                    obligations);
            if (conflict != null) {
                rejection.put(index, conflict);
                continue;
            }
            destination.computeIfAbsent(index, ignored -> new LinkedHashSet<>()).add(needId);
        }
    }

    private static String confirmedConflict(EvidenceObligations.Need need, ChunkSearchHit hit,
            EvidenceInputPolicy.Fragment fragment, EvidenceObligations obligations) {
        if (fragment.association() == EvidenceInputPolicy.Association.CONFLICT)
            return "Confirmed target identifier conflict";
        if (EvidenceInputPolicy.identifiers(need.target()).contains(need.target())
                && !EvidenceObligations.containsName(hit.content(), need.target())) {
            boolean differentRequestedTarget = obligations.needs().stream()
                    .map(EvidenceObligations.Need::target)
                    .filter(target -> !target.isBlank() && !target.equals(need.target()))
                    .filter(target -> EvidenceInputPolicy.identifiers(target).contains(target))
                    .anyMatch(target -> EvidenceObligations.containsName(hit.content(), target));
            String targetFamily = need.target().replaceFirst("[0-9].*$", "");
            boolean differentSameFamilyIdentifier = !targetFamily.isEmpty()
                    && EvidenceInputPolicy.identifiers(hit.content()).stream()
                            .anyMatch(identifier -> !identifier.equals(need.target())
                                    && identifier.replaceFirst("[0-9].*$", "").equals(targetFamily));
            if (differentRequestedTarget || differentSameFamilyIdentifier)
                return "Confirmed different requested target";
        }
        List<String> subjects = obligations.documentSubjects().getOrDefault(hit.documentId(), List.of());
        if (subjects.isEmpty() || need.target().isBlank()) return null;
        List<String> requestedSubjects = obligations.needs().stream().map(EvidenceObligations.Need::target)
                .filter(value -> !value.isBlank()
                        && !EvidenceInputPolicy.identifiers(value).contains(value))
                .filter(value -> EvidenceObligations.containsName(need.fact(), value)).distinct().toList();
        if (requestedSubjects.isEmpty()
                && !EvidenceInputPolicy.identifiers(need.target()).contains(need.target()))
            requestedSubjects = List.of(need.target());
        List<String> expectedSubjects = requestedSubjects;
        return expectedSubjects.size() == 1 && subjects.stream()
                .noneMatch(subject -> subject.equalsIgnoreCase(expectedSubjects.get(0)))
                        ? "Confirmed subject metadata conflict" : null;
    }

    private static EvidenceSufficiency parseStatus(String value) {
        try {
            return EvidenceSufficiency.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            return EvidenceSufficiency.INSUFFICIENT;
        }
    }
}
