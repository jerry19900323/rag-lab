package com.example.raglab.application;

import static com.example.raglab.application.EvaluationTaskDtos.*;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Applies deterministic, explainable checks without making semantic accuracy claims. */
@Component
public class EvaluationRuleScorer {
    public ScoringResult score(EvaluationTaskDtos.TurnSnapshot expected, String answer,
            String route, String behavior, boolean technicalSuccess, List<SourceMatch> sourceMatches) {
        if (!expected.evaluationEnabled()) return new ScoringResult(ScoreStatus.SKIPPED, null, List.of());
        if (!technicalSuccess) return new ScoringResult(ScoreStatus.ERROR, null, List.of(
                new RuleResult("TECHNICAL_EXECUTION", "SUCCESS", "ERROR", ScoreStatus.ERROR,
                        "A technical execution failure cannot count as a correct answer or refusal", true)));
        List<RuleResult> rules = new ArrayList<>();
        if (expected.expectedRoute() != null) rules.add(exact("EXPECTED_ROUTE",
                expected.expectedRoute(), route, "Actual final route differs from the expected route"));
        if (expected.expectedAnswerBehavior() != null) {
            if (behavior == null || "UNKNOWN".equals(behavior))
                rules.add(new RuleResult("EXPECTED_BEHAVIOR",expected.expectedAnswerBehavior(),behavior,
                        ScoreStatus.REVIEW_REQUIRED,"Structured execution data cannot determine answer behavior",false));
            else rules.add(exact("EXPECTED_BEHAVIOR",expected.expectedAnswerBehavior(),behavior,
                    "Actual answer behavior differs from the expected behavior"));
        }
        for (String keyword : expected.requiredKeywords()) {
            boolean hit = contains(answer, keyword);
            rules.add(new RuleResult("REQUIRED_KEYWORD", keyword, hit, hit ? ScoreStatus.PASS : ScoreStatus.FAIL,
                    hit ? "Required keyword was found" : "Required keyword was not found", true));
        }
        for (String keyword : expected.forbiddenKeywords()) {
            boolean hit = contains(answer, keyword);
            rules.add(new RuleResult("FORBIDDEN_KEYWORD", keyword, hit, hit ? ScoreStatus.FAIL : ScoreStatus.PASS,
                    hit ? "Forbidden keyword was found; literal matching may need human review" : "Forbidden keyword was not found", true));
        }
        if (expected.referenceAnswer() != null && !expected.referenceAnswer().isBlank()) {
            boolean match = normalize(answer).equals(normalize(expected.referenceAnswer()));
            rules.add(new RuleResult("REFERENCE_EXACT_MATCH", expected.referenceAnswer(), match,
                    match ? ScoreStatus.PASS : ScoreStatus.REVIEW_REQUIRED,
                    match ? "Normalized exact reference answer match" : "Text differs; semantic equivalence is not evaluated", false));
        }
        for (EvaluationDatasetDtos.ReferenceFact fact : expected.referenceFacts()) {
            if (fact.expectedValue() != null && !fact.expectedValue().isBlank()) {
                boolean match = contains(answer, fact.expectedValue());
                rules.add(new RuleResult("REFERENCE_FACT_VALUE", fact.expectedValue(), match,
                        match ? ScoreStatus.PASS : ScoreStatus.REVIEW_REQUIRED,
                        match ? "Literal expected value was found" : "Fact semantics require human review", false));
            } else {
                rules.add(new RuleResult("REFERENCE_FACT", fact.fact(), null, ScoreStatus.REVIEW_REQUIRED,
                        "No deterministic value check is configured", false));
            }
        }
        List<EvaluationDatasetDtos.ExpectedSourceView> expectedSources = expected.expectedSources();
        if (!expectedSources.isEmpty()) {
            long expectedCount = expectedSources.size();
            long retrieved = countMatched(sourceMatches, "RETRIEVED");
            long contextual = countMatched(sourceMatches, "CONTEXT");
            long cited = countMatched(sourceMatches, "CITED");
            rules.add(sourceRule("EXPECTED_SOURCE_RETRIEVED", expectedCount, retrieved));
            rules.add(sourceRule("EXPECTED_SOURCE_CONTEXT", expectedCount, contextual));
            rules.add(sourceRule("EXPECTED_SOURCE_CITED", expectedCount, cited));
        }
        boolean failed = rules.stream().anyMatch(rule -> rule.scored() && rule.result() == ScoreStatus.FAIL);
        boolean review = rules.stream().anyMatch(rule -> rule.result() == ScoreStatus.REVIEW_REQUIRED);
        boolean hasDeterministicChecks = rules.stream().anyMatch(RuleResult::scored);
        ScoreStatus status = failed ? ScoreStatus.FAIL : review || !hasDeterministicChecks
                ? ScoreStatus.REVIEW_REQUIRED : ScoreStatus.PASS;
        long passed = rules.stream().filter(rule -> rule.scored() && rule.result() == ScoreStatus.PASS).count();
        long denominator = rules.stream().filter(RuleResult::scored).count();
        Double score = denominator == 0 ? null : 100.0 * passed / denominator;
        return new ScoringResult(status, score, List.copyOf(rules));
    }

    private RuleResult exact(String code, Object expected, Object actual, String failure) {
        boolean match = actual != null && expected.toString().equals(actual.toString());
        return new RuleResult(code, expected, actual, match ? ScoreStatus.PASS : ScoreStatus.FAIL,
                match ? "Configured value matched" : failure, true);
    }

    private RuleResult sourceRule(String code, long expected, long matched) {
        boolean pass = matched == expected;
        return new RuleResult(code, expected, matched, pass ? ScoreStatus.PASS : ScoreStatus.FAIL,
                pass ? "All expected sources matched" : "One or more expected sources were not matched", true);
    }

    private long countMatched(List<SourceMatch> matches, String stage) {
        return matches.stream().filter(match -> match.matched() && stage.equals(match.stage()))
                .map(match -> match.documentId() + "|" + match.ingestionId() + "|" + match.chunkIndex())
                .distinct().count();
    }

    static boolean contains(String actual, String expected) {
        if (actual == null || expected == null || expected.isBlank()) return false;
        String haystack = normalize(actual);
        String needle = normalize(expected);
        int occurrence=haystack.indexOf(needle);
        if (occurrence<0) return false;
        Matcher numbers = Pattern.compile("\\d+(?:\\.\\d+)?%?").matcher(needle);
        while (numbers.find()) {
            int start=occurrence+numbers.start(),end=occurrence+numbers.end();
            if(numbers.start()==0){
                char actualBefore=start==0?' ':haystack.charAt(start-1);
                if(isLeftNumericContinuation(actualBefore,haystack,start))return false;
                boolean dateSeparator=actualBefore=='-'&&start>=2&&Character.isDigit(haystack.charAt(start-2));
                if((actualBefore=='-'||actualBefore=='+')&&!dateSeparator&&needle.charAt(0)!=actualBefore)return false;
                if((needle.charAt(0)=='-'||needle.charAt(0)=='+')&&actualBefore!=needle.charAt(0))return false;
            } else {
                char expectedBefore=needle.charAt(numbers.start()-1);
                if((expectedBefore=='-'||expectedBefore=='+')&&haystack.charAt(start-1)!=expectedBefore)return false;
            }
            if(numbers.end()==needle.length()){
                char actualAfter=end==haystack.length()?' ':haystack.charAt(end);
                if(isRightNumericContinuation(actualAfter,haystack,end))return false;
            }
        }
        return true;
    }

    private static boolean isLeftNumericContinuation(char value,String text,int position) {
        if(Character.isDigit(value)||value=='.')return true;
        return value==','&&position>1&&Character.isDigit(text.charAt(position-2));
    }
    private static boolean isRightNumericContinuation(char value,String text,int position) {
        if(Character.isDigit(value)||value=='.')return true;
        return value==','&&position>0&&Character.isDigit(text.charAt(position-1));
    }

    static String normalize(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("(?<=\\d)\\s+(?=[\\p{L}%])", "")
                .replaceAll("(?<=[\\p{L}%])\\s+(?=\\d)", "")
                .replaceAll("\\s+", " ").trim();
    }

    public record ScoringResult(ScoreStatus status, Double score, List<RuleResult> details) {}
}
