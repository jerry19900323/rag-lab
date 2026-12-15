package com.example.raglab.application;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds bounded evidence text and applies only high-confidence identifier constraints. */
public final class EvidenceInputPolicy {
    private static final int TOTAL_CHARACTERS = 20_000;
    private static final int MAX_PER_PASSAGE = 3_000;
    private static final String GAP = "\n[Omitted source text; nonadjacent passages]\n";
    private static final Pattern TOKEN = Pattern.compile("(?<![\\p{L}\\p{N}])[A-Za-z][A-Za-z0-9-]{4,}(?![\\p{L}\\p{N}])");
    private static final Pattern ATTRIBUTED_VALUE = Pattern.compile(
            ".{0,100}(?:[=:]|\\bIS\\b|\\p{IsHan}{2,20}).{0,20}\\p{N}", Pattern.DOTALL);

    private EvidenceInputPolicy() {}

    public enum Association { EXACT_MATCH, ASSOCIATED, CONFLICT, UNKNOWN }
    public record Fragment(String text, int originalLength, List<String> ranges, String strategy,
            boolean truncated, Association association, boolean targetInSource, boolean targetInInput) {}
    public record Plan(List<String> targets, List<Fragment> fragments) {
        public Plan { targets = List.copyOf(targets); fragments = List.copyOf(fragments); }
    }

    public static Plan prepare(String question, List<ChunkSearchHit> candidates) {
        List<String> targets = identifiers(question);
        List<Fragment> fragments = new ArrayList<>();
        int remaining = TOTAL_CHARACTERS;
        int count = candidates.size();
        for (int index = 0; index < count; index++) {
            ChunkSearchHit hit = candidates.get(index);
            int reserve = Math.max(0, count - index - 1) * 500;
            int allowance = Math.min(MAX_PER_PASSAGE, Math.max(0, remaining - reserve));
            Fragment fragment = fragment(hit.content(), question, targets, allowance);
            fragments.add(fragment);
            remaining -= fragment.text().length();
        }
        for (int index = 0; index < count; index++) {
            Fragment current = fragments.get(index);
            if (current.association() != Association.UNKNOWN || targets.isEmpty()) continue;
            ChunkSearchHit hit = candidates.get(index);
            boolean adjacent = false;
            for (int other = 0; other < count; other++) {
                if (other == index || fragments.get(other).association() != Association.EXACT_MATCH) continue;
                ChunkSearchHit linked = candidates.get(other);
                if (hit.documentId().equals(linked.documentId())
                        && hit.ingestionId().equals(linked.ingestionId())
                        && Math.abs(hit.chunkIndex() - linked.chunkIndex()) == 1
                        && Math.abs(hit.startOffset() - linked.endOffset()) <= 200)
                    adjacent = true;
            }
            if (adjacent) fragments.set(index, new Fragment(current.text(), current.originalLength(),
                    current.ranges(), current.strategy(), current.truncated(), Association.ASSOCIATED,
                    current.targetInSource(), current.targetInInput()));
        }
        return new Plan(targets, fragments);
    }

    static List<String> identifiers(String question) {
        if (question == null) return List.of();
        int marker = question.lastIndexOf("Original user question: ");
        if (marker >= 0) {
            List<String> original = identifiersRaw(question.substring(marker + 24));
            Set<String> merged = new LinkedHashSet<>(original);
            for (String resolved : identifiersRaw(question.substring(0, marker))) {
                String family = resolved.replaceFirst("[0-9].*$", "");
                if (original.stream().noneMatch(value -> !family.isEmpty()
                        && value.startsWith(family))) merged.add(resolved);
            }
            return List.copyOf(merged);
        }
        return identifiersRaw(question);
    }

    private static List<String> identifiersRaw(String question) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = TOKEN.matcher(Normalizer.normalize(question, Normalizer.Form.NFKC));
        while (matcher.find()) {
            String raw = matcher.group();
            long letters = raw.chars().filter(Character::isLetter).count();
            long digits = raw.chars().filter(Character::isDigit).count();
            boolean distinctive = raw.chars().anyMatch(Character::isUpperCase) || raw.contains("-");
            if (letters >= 2 && digits >= 2 && distinctive)
                found.add(raw.toUpperCase(java.util.Locale.ROOT));
        }
        return List.copyOf(found);
    }

    private static Fragment fragment(String content, String question, List<String> targets, int allowance) {
        String source = content == null ? "" : content;
        String normalized = Normalizer.normalize(source, Normalizer.Form.NFKC)
                .toUpperCase(java.util.Locale.ROOT);
        List<Integer> positions = new ArrayList<>();
        for (String target : targets) {
            Matcher matcher = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(target)
                    + "(?![\\p{L}\\p{N}])").matcher(normalized);
            while (matcher.find()) positions.add(matcher.start());
        }
        boolean targetInSource = !positions.isEmpty();
        Association association = targetInSource
                ? hasUnrequestedPeer(normalized, targets) ? Association.UNKNOWN : Association.EXACT_MATCH
                : conflictingTarget(normalized, targets) ? Association.CONFLICT : Association.UNKNOWN;
        if (source.length() <= allowance)
            return new Fragment(source, source.length(), List.of("0:" + source.length()), "FULL", false,
                    association, targetInSource, targetInSource);
        if (allowance <= GAP.length() + 30)
            return new Fragment("", source.length(), List.of(), "OMITTED", true, association,
                    targetInSource, false);
        if (positions.isEmpty()) positions.addAll(queryTermPositions(source, question));
        if (positions.size() == 1 && source.length() > allowance * 3 / 2) {
            positions.add(source.length() / 2);
            positions.add(source.length() - 1);
        }
        if (positions.isEmpty()) {
            positions.add(0);
            positions.add(source.length() / 2);
            positions.add(source.length() - 1);
        }
        positions.sort(Integer::compareTo);
        int windows = Math.min(3, positions.size());
        int width = Math.max(40, (allowance - GAP.length() * (windows - 1)) / windows);
        List<int[]> ranges = new ArrayList<>();
        for (int index = 0; index < windows; index++) {
            int anchor = positions.get(index * positions.size() / windows);
            int start = Math.max(0, Math.min(source.length() - width, anchor - width / 3));
            int end = Math.min(source.length(), start + width);
            if (!ranges.isEmpty() && start <= ranges.get(ranges.size() - 1)[1])
                ranges.get(ranges.size() - 1)[1] = Math.max(end, ranges.get(ranges.size() - 1)[1]);
            else ranges.add(new int[] {start, end});
        }
        StringBuilder selected = new StringBuilder();
        List<String> rangeLabels = new ArrayList<>();
        for (int[] range : ranges) {
            if (!selected.isEmpty()) selected.append(GAP);
            selected.append(source, range[0], range[1]);
            rangeLabels.add(range[0] + ":" + range[1]);
        }
        String text = selected.substring(0, Math.min(allowance, selected.length()));
        boolean targetInInput = targets.stream().anyMatch(target -> containsIdentifier(text, target));
        return new Fragment(text, source.length(), rangeLabels,
                targetInSource ? "IDENTIFIER_WINDOWS" : "DISTRIBUTED_WINDOWS", true,
                association, targetInSource, targetInInput);
    }

    private static List<Integer> queryTermPositions(String source, String question) {
        List<Integer> positions = new ArrayList<>();
        if (question == null) return positions;
        Matcher words = Pattern.compile("[\\p{L}]{4,}").matcher(question);
        while (words.find() && positions.size() < 3) {
            int position = source.toLowerCase(java.util.Locale.ROOT).indexOf(
                    words.group().toLowerCase(java.util.Locale.ROOT));
            if (position >= 0) positions.add(position);
        }
        return positions;
    }

    private static boolean conflictingTarget(String source, List<String> targets) {
        if (targets.isEmpty()) return false;
        Matcher matcher = TOKEN.matcher(source);
        while (matcher.find()) {
            String other = matcher.group();
            if (targets.contains(other)) continue;
            String prefix = other.replaceFirst("[0-9].*$", "");
            if (prefix.length() < 2 || targets.stream().noneMatch(target -> target.startsWith(prefix))) continue;
            String local = source.substring(matcher.start(), Math.min(source.length(), matcher.end() + 140));
            if (ATTRIBUTED_VALUE.matcher(local).find()) return true;
        }
        return false;
    }

    private static boolean hasUnrequestedPeer(String source, List<String> targets) {
        Matcher matcher = TOKEN.matcher(source);
        while (matcher.find()) {
            String other = matcher.group();
            if (targets.contains(other)) continue;
            String family = other.replaceFirst("[0-9].*$", "");
            if (family.length() >= 2 && targets.stream().anyMatch(target -> target.startsWith(family)))
                return true;
        }
        return false;
    }

    private static boolean containsIdentifier(String text, String identifier) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(identifier)
                + "(?![\\p{L}\\p{N}])").matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toUpperCase(java.util.Locale.ROOT)).find();
    }
}
