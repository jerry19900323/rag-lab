package com.example.raglab.application;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable proof requirements derived before the evidence model is called. */
public record EvidenceObligations(List<Need> needs, Map<String, List<String>> documentSubjects,
        String originalQuestion, String resolvedQuestion, boolean decompositionComplete,
        String decompositionSource) {
    private static final Pattern SUBJECT = Pattern.compile("(?:^|; )Subject: ([^;]+)");

    public EvidenceObligations(List<Need> needs, Map<String, List<String>> documentSubjects,
            String originalQuestion, String resolvedQuestion) {
        this(needs, documentSubjects, originalQuestion, resolvedQuestion, false, "LEGACY_OR_UNSPECIFIED");
    }

    public EvidenceObligations {
        needs = List.copyOf(needs);
        documentSubjects = documentSubjects.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
        decompositionSource = decompositionSource == null || decompositionSource.isBlank()
                ? "UNSPECIFIED" : decompositionSource;
    }

    public enum Scope { EXPLICIT_TARGET, ROUTED_FACT, OPEN_QUESTION }

    public record Need(String id, String target, String object, String fact, String condition,
            boolean open, Scope scope, boolean independentlyVerifiable, boolean completenessRequired,
            String completenessSource, String subject, String subjectType, String action, String timeScope,
            String unit, String subjectSource, String subjectFieldStatus, String factSource,
            boolean structureDegraded, String degradationReason) {
        public Need(String id, String target, String object, String fact, String condition,
                boolean open, Scope scope, boolean independentlyVerifiable, boolean completenessRequired,
                String completenessSource) {
            this(id, target, object, fact, condition, open, scope, independentlyVerifiable,
                    completenessRequired, completenessSource, "", "UNKNOWN", "", "", "", "UNAVAILABLE",
                    "NOT_RETURNED", "LEGACY", false, "");
        }

        public Need(String id, String target, String object, String fact, String condition,
                boolean open, Scope scope, boolean independentlyVerifiable, boolean completenessRequired,
                String completenessSource, String subject, String subjectType) {
            this(id, target, object, fact, condition, open, scope, independentlyVerifiable, completenessRequired,
                    completenessSource, subject, subjectType, "", "", "", "UNSPECIFIED", "VALID",
                    "ROUTING_REQUIREMENT", false, "");
        }

        public Need(String id, String target, String fact, boolean open, Scope scope) {
            this(id, target, "", fact, "", open, scope, !open, open, "LEGACY_SCOPE");
        }

        public Need(String id, String target, String fact, boolean open) {
            this(id, target, "", fact, "", open, open ? Scope.OPEN_QUESTION : Scope.EXPLICIT_TARGET,
                    !open, open, "LEGACY_SCOPE");
        }

        public Need {
            target = target == null ? "" : target.trim();
            object = object == null ? "" : object.trim();
            fact = fact == null ? "" : fact.trim();
            condition = condition == null ? "" : condition.trim();
            subject = subject == null ? "" : subject.trim();
            subjectType = subjectType == null || subjectType.isBlank()
                    ? "UNKNOWN" : subjectType.trim().toUpperCase(Locale.ROOT);
            action = clean(action);
            timeScope = clean(timeScope);
            unit = clean(unit);
            subjectSource = clean(subjectSource);
            subjectFieldStatus = subjectFieldStatus == null || subjectFieldStatus.isBlank()
                    ? "NOT_RETURNED" : subjectFieldStatus.trim().toUpperCase(Locale.ROOT);
            factSource = clean(factSource);
            degradationReason = clean(degradationReason);
            scope = scope == null ? Scope.OPEN_QUESTION : scope;
            completenessSource = completenessSource == null ? "UNSPECIFIED" : completenessSource;
        }

        private static String clean(String value) { return value == null ? "" : value.trim(); }
    }

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles) {
        return build(original, resolved, profiles, List.of());
    }

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles,
            List<String> routedFacts) {
        return build(original, resolved, profiles, routedFacts, List.of(), false);
    }

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles,
            ChatRoutingDecision decision) {
        List<String> legacyFacts = decision == null ? List.of()
                : !decision.evidenceRequirementsFieldPresent()
                        || decision.rawEvidenceRequirementCount() == 0
                                && decision.invalidEvidenceRequirementCount() == 0
                        ? decision.evidenceFacts() : List.of();
        EvidenceObligations built = build(original, resolved, profiles,
                legacyFacts,
                decision == null ? List.of() : decision.evidenceRequirements(),
                decision != null && decision.evidencePlanComplete());
        if (decision == null) return built;
        String source = built.decompositionSource() + "_" + decision.evidencePlanStatus()
                + "_INVALID_REQUIREMENTS_" + decision.invalidEvidenceRequirementCount();
        return new EvidenceObligations(built.needs(), built.documentSubjects(), built.originalQuestion(),
                built.resolvedQuestion(), built.decompositionComplete(), source);
    }

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles,
            List<String> routedFacts, List<ChatRoutingDecision.FactRequirement> requirements,
            boolean decompositionComplete) {
        String raw = original == null ? "" : original;
        String standalone = resolved == null || resolved.isBlank() ? raw : resolved;
        List<String> targets = new ArrayList<>(EvidenceInputPolicy.identifiers(raw));
        for (String target : EvidenceInputPolicy.identifiers(standalone))
            if (targets.stream().noneMatch(value -> sameIdentifier(value, target))) targets.add(target);
        Map<String, List<String>> subjects = new LinkedHashMap<>();
        for (DocumentProfileHit profile : profiles) {
            Matcher matcher = SUBJECT.matcher(profile.metadataDescription());
            List<String> values = new ArrayList<>();
            while (matcher.find()) {
                String value = matcher.group(1).trim();
                if (!value.isEmpty()) values.add(value);
            }
            if (values.isEmpty()) continue;
            subjects.put(profile.documentId(), List.copyOf(values));
        }
        List<Need> needs = new ArrayList<>();
        List<ChatRoutingDecision.FactRequirement> validRequirements = requirements == null
                ? List.of() : requirements.stream().filter(java.util.Objects::nonNull)
                        .filter(value -> !value.fact().isBlank()).limit(8).toList();
        List<String> facts = routedFacts == null ? List.of() : routedFacts.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().limit(8).toList();
        boolean ambiguousLegacyMapping = validRequirements.isEmpty() && targets.size() > 1 && facts.size() > 1;
        boolean targetMappingTruncated = validRequirements.stream().anyMatch(value -> value.targets().size() > 8);
        boolean reliablePlan = decompositionComplete && !targetMappingTruncated && (validRequirements.isEmpty()
                ? !facts.isEmpty() && !ambiguousLegacyMapping
                : validRequirements.stream().allMatch(value -> value.independentlyVerifiable()
                        && !(value.targets().isEmpty() && targets.size() > 1)));
        if (!validRequirements.isEmpty()) {
            for (ChatRoutingDecision.FactRequirement requirement : validRequirements)
                addRequirement(needs, targets, requirement, reliablePlan, raw);
            if (!reliablePlan) {
                needs.add(new Need(nextId(needs), "", "", raw, "", true, Scope.OPEN_QUESTION,
                        false, true, "OVERALL_REQUEST_UNRESOLVED", "", "UNKNOWN", "", "", "",
                        "UNKNOWN", "NOT_APPLICABLE", "ORIGINAL_USER_QUESTION", true,
                        "FACT_PLAN_INCOMPLETE"));
            }
        } else {
            addLegacyRequirements(needs, targets, facts, raw, reliablePlan);
        }
        if (needs.isEmpty()) addOpenNeeds(needs, targets, raw, "NO_RELIABLE_FACT_PLAN");
        String source = !validRequirements.isEmpty() ? "ROUTING_FACT_REQUIREMENTS"
                : routedFacts != null && !routedFacts.isEmpty() ? "ROUTING_EVIDENCE_FACTS"
                        : "FULL_QUESTION_FALLBACK";
        String planSource = reliablePlan ? source
                : decompositionComplete ? source + "_MAPPING_UNCERTAIN" : source + "_INCOMPLETE";
        return new EvidenceObligations(needs, subjects, raw, standalone, reliablePlan, planSource);
    }

    private static void addRequirement(List<Need> needs, List<String> knownTargets,
            ChatRoutingDecision.FactRequirement requirement, boolean decompositionComplete, String fullQuestion) {
        List<String> mappedTargets = new ArrayList<>();
        for (String requested : requirement.targets().stream().limit(8).toList()) {
            String known = knownTargets.stream().filter(value -> sameIdentifier(value, requested)).findFirst()
                    .orElse(requested);
            addDistinctTarget(mappedTargets, known);
        }
        if (mappedTargets.isEmpty()) {
            if (knownTargets.size() == 1) mappedTargets.add(knownTargets.get(0));
        }
        boolean independentlyVerifiable = requirement.independentlyVerifiable();
        boolean completenessRequired = !independentlyVerifiable;
        if (!independentlyVerifiable) {
            List<String> openTargets = mappedTargets.isEmpty() ? List.of("") : mappedTargets;
            for (String target : openTargets)
                needs.add(new Need(nextId(needs), target, requirement.object(),
                        requirement.fact().isBlank() ? fullQuestion : requirement.fact(),
                        requirement.condition(), true, Scope.OPEN_QUESTION, false, true,
                        "ROUTER_MARKED_NON_ATOMIC", requirement.subject(), requirement.subjectType(),
                        requirement.action(), requirement.timeScope(), requirement.unit(), requirement.subjectSource(),
                        requirement.subjectFieldStatus(), requirement.factSource(), true,
                        "ROUTER_MARKED_NON_ATOMIC"));
            return;
        }
        if (mappedTargets.isEmpty()) {
            needs.add(new Need(nextId(needs), "", requirement.object(), requirement.fact(), requirement.condition(),
                    false, Scope.ROUTED_FACT,
                    true, completenessRequired, "ROUTING_FACT_REQUIREMENTS",
                    requirement.subject(), requirement.subjectType(), requirement.action(), requirement.timeScope(),
                    requirement.unit(), requirement.subjectSource(), requirement.subjectFieldStatus(),
                    requirement.factSource(), requirement.structureDegraded(),
                    requirement.structureDegraded() ? requirement.degradationReason()
                            : ""));
            return;
        }
        for (String target : mappedTargets)
            needs.add(new Need(nextId(needs), target, requirement.object(), requirement.fact(),
                    requirement.condition(), false, Scope.EXPLICIT_TARGET,
                    true, completenessRequired, "ROUTING_FACT_REQUIREMENTS",
                    requirement.subject(), requirement.subjectType(), requirement.action(), requirement.timeScope(),
                    requirement.unit(), requirement.subjectSource(), requirement.subjectFieldStatus(),
                    requirement.factSource(), requirement.structureDegraded(),
                    requirement.structureDegraded() ? requirement.degradationReason()
                            : ""));
    }

    private static void addLegacyRequirements(List<Need> needs, List<String> targets, List<String> facts,
            String fullQuestion, boolean decompositionComplete) {
        if (facts.isEmpty()) {
            addOpenNeeds(needs, targets, fullQuestion, "FULL_QUESTION_FALLBACK");
            return;
        }
        if (targets.size() > 1 && facts.size() > 1) {
            addOpenNeeds(needs, targets, fullQuestion, "AMBIGUOUS_LEGACY_FACT_MAPPING");
            return;
        }
        List<String> applicableTargets = targets.isEmpty() ? List.of("") : targets;
        for (String fact : facts) {
            for (String target : applicableTargets) {
                boolean requireCompleteness = !decompositionComplete;
                needs.add(new Need(nextId(needs), target, "", fact, "", requireCompleteness,
                        requireCompleteness ? Scope.OPEN_QUESTION
                                : target.isBlank() ? Scope.ROUTED_FACT : Scope.EXPLICIT_TARGET,
                        true, requireCompleteness, "ROUTING_EVIDENCE_FACTS"));
            }
        }
    }

    private static void addOpenNeeds(List<Need> needs, List<String> targets, String fullQuestion, String source) {
        List<String> applicableTargets = targets == null || targets.isEmpty() ? List.of("") : targets;
        for (String target : applicableTargets)
            needs.add(new Need(nextId(needs), target, "", fullQuestion, "", true, Scope.OPEN_QUESTION,
                    false, true, source));
    }

    private static String nextId(List<Need> needs) {
        return "N" + (needs.size() + 1);
    }

    private static String clean(String value) { return value == null ? "" : value.trim(); }

    private static void addDistinctTarget(List<String> values, String target) {
        if (target != null && !target.isBlank() && values.stream().noneMatch(value -> sameIdentifier(value, target)))
            values.add(target.trim());
    }

    private static boolean sameIdentifier(String left, String right) {
        return Normalizer.normalize(left, Normalizer.Form.NFKC)
                .equalsIgnoreCase(Normalizer.normalize(right, Normalizer.Form.NFKC));
    }

    static boolean containsName(String text, String name) {
        if (text == null || name == null || name.isBlank()) return false;
        String haystack = Normalizer.normalize(text, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        String needle = Normalizer.normalize(name, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        Matcher matcher = Pattern.compile("(?<![A-Z0-9])" + Pattern.quote(needle)
                + "(?![A-Z0-9])").matcher(haystack);
        if (matcher.find()) return true;
        return needle.codePoints().anyMatch(codepoint -> Character.UnicodeScript.of(codepoint)
                == Character.UnicodeScript.HAN) && haystack.contains(needle);
    }
}
