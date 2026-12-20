package com.example.raglab.application;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Computes final reviewed evidence status from validated relations and need completeness. */
final class EvidenceCoverageDecision {
    record Decision(EvidenceSufficiency relationCoverageStatus, EvidenceSufficiency finalEvidenceStatus,
            List<String> supportedNeedIds, List<String> uncoveredNeedIds,
            List<String> partiallySupportedNeedIds, EvidenceSufficiency modelSuggestedSufficiency,
            boolean coverageConflict, String reason, int acceptedRelationCount,
            boolean decompositionComplete) {}

    private EvidenceCoverageDecision() {}

    static Decision calculate(EvidenceObligations obligations,
            List<ChatCompletionClient.SourceJudgment> judgments) {
        Set<String> supported = new LinkedHashSet<>();
        Set<String> uncertain = new LinkedHashSet<>();
        Set<String> partial = new LinkedHashSet<>();
        Set<String> acceptedRelationKeys = new LinkedHashSet<>();
        Map<String, EvidenceObligations.Need> needs = obligations.needs().stream().collect(
                java.util.stream.Collectors.toMap(EvidenceObligations.Need::id, value -> value,
                        (left, right) -> left, java.util.LinkedHashMap::new));
        Map<String, Set<EvidenceReviewProtocol.NeedCoverage>> reported = new java.util.LinkedHashMap<>();
        for (ChatCompletionClient.SourceJudgment judgment : judgments) {
            if (judgment.accepted()) supported.addAll(judgment.supportedNeedIds());
            uncertain.addAll(judgment.uncertainNeedIds());
            for (EvidenceRelationJudgment relation : judgment.relationJudgments())
                if ("ACCEPTED".equals(relation.validationStatus()))
                    acceptedRelationKeys.add(relation.needId() + ":" + stableSourceKey(judgment.hit()));
            judgment.needCoverage().forEach((id, value) -> {
                if (needs.containsKey(id)) {
                    reported.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(parseCoverage(value));
                }
            });
        }

        Set<String> complete = new LinkedHashSet<>();
        Set<String> observedPartial = new LinkedHashSet<>();
        for (EvidenceObligations.Need need : obligations.needs()) {
            boolean hasSupport = supported.contains(need.id());
            boolean hasUncertainty = uncertain.contains(need.id());
            Set<EvidenceReviewProtocol.NeedCoverage> needCoverageValues = reported.getOrDefault(need.id(), Set.of());
            EvidenceReviewProtocol.NeedCoverage modelCoverage = aggregateCoverage(needCoverageValues);
            boolean explicitlyIncomplete = modelCoverage == EvidenceReviewProtocol.NeedCoverage.PARTIAL
                    || modelCoverage == EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED
                    || modelCoverage == EvidenceReviewProtocol.NeedCoverage.INVALID;
            boolean completenessConfirmed = modelCoverage == EvidenceReviewProtocol.NeedCoverage.COMPLETE;
            if (hasSupport && !explicitlyIncomplete && completenessConfirmed) {
                complete.add(need.id());
            } else if (hasSupport || hasUncertainty) {
                observedPartial.add(need.id());
                if (hasSupport || modelCoverage == EvidenceReviewProtocol.NeedCoverage.PARTIAL)
                    partial.add(need.id());
            }
        }
        for (String id : supported) if (needs.containsKey(id) && observedPartial.contains(id)) partial.add(id);
        partial.retainAll(observedPartial);

        List<String> orderedSupported = obligations.needs().stream().map(EvidenceObligations.Need::id)
                .filter(supported::contains).toList();
        List<String> orderedUncovered = obligations.needs().stream().map(EvidenceObligations.Need::id)
                .filter(id -> !complete.contains(id)).toList();
        List<String> orderedPartial = obligations.needs().stream().map(EvidenceObligations.Need::id)
                .filter(partial::contains).toList();
        EvidenceSufficiency relationStatus = supported.isEmpty()
                ? uncertain.isEmpty() ? EvidenceSufficiency.INSUFFICIENT : EvidenceSufficiency.PARTIAL
                : obligations.needs().stream().allMatch(need -> supported.contains(need.id()))
                        ? EvidenceSufficiency.SUFFICIENT : EvidenceSufficiency.PARTIAL;
        Set<EvidenceSufficiency> suggestions = judgments.stream()
                .map(ChatCompletionClient.SourceJudgment::modelSufficiency)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        EvidenceSufficiency suggestion = suggestions.isEmpty() ? null
                : suggestions.contains(EvidenceSufficiency.PARTIAL) ? EvidenceSufficiency.PARTIAL
                        : suggestions.contains(EvidenceSufficiency.INSUFFICIENT) ? EvidenceSufficiency.INSUFFICIENT
                                : EvidenceSufficiency.SUFFICIENT;
        boolean allNeedsCovered = !obligations.needs().isEmpty()
                && complete.size() == obligations.needs().size();
        boolean preservePartialForUncertifiedPlan = allNeedsCovered && !obligations.decompositionComplete()
                && suggestion == EvidenceSufficiency.PARTIAL;
        boolean allComplete = allNeedsCovered && !preservePartialForUncertifiedPlan;
        EvidenceSufficiency finalStatus = allComplete ? EvidenceSufficiency.SUFFICIENT
                : !supported.isEmpty() || !uncertain.isEmpty() || !observedPartial.isEmpty()
                        ? EvidenceSufficiency.PARTIAL : EvidenceSufficiency.INSUFFICIENT;
        boolean conflictingCompleteness = reported.values().stream().anyMatch(values ->
                values.contains(EvidenceReviewProtocol.NeedCoverage.COMPLETE)
                        && (values.contains(EvidenceReviewProtocol.NeedCoverage.PARTIAL)
                                || values.contains(EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED)
                                || values.contains(EvidenceReviewProtocol.NeedCoverage.INVALID)))
                || reported.values().stream().anyMatch(values -> values.contains(
                        EvidenceReviewProtocol.NeedCoverage.PARTIAL)
                        && values.contains(EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED));
        boolean conflict = suggestions.size() > 1 || suggestion != null && suggestion != finalStatus
                || conflictingCompleteness
                || preservePartialForUncertifiedPlan;
        String reason;
        if (preservePartialForUncertifiedPlan) reason = "PARTIAL_SUGGESTION_UNCERTIFIED_NEED_PLAN";
        else if (allComplete) reason = conflict ? "ALL_NEEDS_COMPLETE_MODEL_SUGGESTION_DISAGREES"
                : "ALL_NEEDS_COMPLETE";
        else if (!orderedPartial.isEmpty()) reason = "OPEN_OR_PARTIAL_NEED_COVERAGE";
        else if (!uncertain.isEmpty()) reason = "SUPPORT_RELATION_UNCERTAIN";
        else if (!supported.isEmpty()) reason = "SOME_NEEDS_UNCOVERED";
        else reason = "NO_VALIDATED_SUPPORT";
        return new Decision(relationStatus, finalStatus, orderedSupported, orderedUncovered,
                orderedPartial, suggestion, conflict, reason, acceptedRelationKeys.size(),
                obligations.decompositionComplete());
    }

    private static String stableSourceKey(ChunkSearchHit hit) {
        return hit.documentId() + ":" + hit.ingestionId() + ":" + hit.chunkIndex();
    }

    private static EvidenceReviewProtocol.NeedCoverage parseCoverage(String value) {
        if (value == null) return EvidenceReviewProtocol.NeedCoverage.UNKNOWN;
        try {
            return EvidenceReviewProtocol.NeedCoverage.valueOf(value);
        } catch (IllegalArgumentException failure) {
            return EvidenceReviewProtocol.NeedCoverage.INVALID;
        }
    }

    private static EvidenceReviewProtocol.NeedCoverage aggregateCoverage(
            Set<EvidenceReviewProtocol.NeedCoverage> values) {
        if (values.contains(EvidenceReviewProtocol.NeedCoverage.INVALID))
            return EvidenceReviewProtocol.NeedCoverage.INVALID;
        if (values.contains(EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED))
            return EvidenceReviewProtocol.NeedCoverage.UNSUPPORTED;
        if (values.contains(EvidenceReviewProtocol.NeedCoverage.PARTIAL))
            return EvidenceReviewProtocol.NeedCoverage.PARTIAL;
        if (values.contains(EvidenceReviewProtocol.NeedCoverage.COMPLETE))
            return EvidenceReviewProtocol.NeedCoverage.COMPLETE;
        return EvidenceReviewProtocol.NeedCoverage.UNKNOWN;
    }
}
