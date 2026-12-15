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
        String originalQuestion, String resolvedQuestion) {
    private static final Pattern SUBJECT = Pattern.compile("(?:^|; )Subject: ([^;]+)");

    public EvidenceObligations {
        needs = List.copyOf(needs);
        documentSubjects = documentSubjects.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }

    public record Need(String id, String target, String fact, boolean open) {}

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles) {
        return build(original, resolved, profiles, List.of());
    }

    public static EvidenceObligations build(String original, String resolved, List<DocumentProfileHit> profiles,
            List<String> routedFacts) {
        String raw = original == null ? "" : original;
        String standalone = resolved == null || resolved.isBlank() ? raw : resolved;
        List<String> targets = new ArrayList<>(EvidenceInputPolicy.identifiers(raw));
        for (String target : EvidenceInputPolicy.identifiers(standalone))
            if (targets.isEmpty() || targets.stream().noneMatch(value -> sameFamily(value, target)))
                targets.add(target);
        Map<String, List<String>> subjects = new LinkedHashMap<>();
        Set<String> natural = new LinkedHashSet<>();
        for (DocumentProfileHit profile : profiles) {
            Matcher matcher = SUBJECT.matcher(profile.metadataDescription());
            List<String> values = new ArrayList<>();
            while (matcher.find()) {
                String value = matcher.group(1).trim();
                if (!value.isEmpty()) values.add(value);
            }
            if (values.isEmpty()) continue;
            subjects.put(profile.documentId(), List.copyOf(values));
            for (String value : values)
                if (containsName(raw, value) || containsName(standalone, value)) natural.add(value);
        }
        for (String subject : natural) if (!targets.contains(subject)) targets.add(subject);
        String fact = routedFacts != null && routedFacts.size() == 1
                && routedFacts.get(0) != null && !routedFacts.get(0).isBlank()
                        ? routedFacts.get(0).trim() : standalone;
        List<Need> needs = new ArrayList<>();
        if (targets.isEmpty()) {
            needs.add(new Need("N1", "", fact, true));
        } else {
            for (String target : targets)
                needs.add(new Need("N" + (needs.size() + 1), target, fact, false));
        }
        return new EvidenceObligations(needs, subjects, raw, standalone);
    }

    private static boolean sameFamily(String left, String right) {
        String a = left.replaceFirst("[0-9].*$", "");
        String b = right.replaceFirst("[0-9].*$", "");
        return !a.isEmpty() && a.equals(b);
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
