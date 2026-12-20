package com.example.raglab.application;

import static com.example.raglab.application.EvaluationTaskDtos.*;
import static org.junit.jupiter.api.Assertions.*;

import com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceView;
import com.example.raglab.application.EvaluationDatasetDtos.VersionPolicy;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvaluationRuleScorerTest {
    private final EvaluationRuleScorer scorer=new EvaluationRuleScorer();

    @Test void normalizesUnicodeAndWhitespaceBetweenNumberAndUnit(){
        assertTrue(EvaluationRuleScorer.contains("有效期为 17 分钟", "17分钟"));
        assertTrue(EvaluationRuleScorer.contains("Rate: 50％", "50%"));
    }
    @Test void numericBoundaryDoesNotMatchSeventeenInsideOneHundredSeventeen(){
        assertFalse(EvaluationRuleScorer.contains("有效期为117分钟", "17分钟"));
        assertTrue(EvaluationRuleScorer.contains("有效期为17分钟", "17分钟"));
    }
    @Test void preservesDecimalSignDateAndCurrencyCharacters(){
        assertTrue(EvaluationRuleScorer.contains("-1.25% on 2026-12-19 costs $12.50", "-1.25%"));
        assertTrue(EvaluationRuleScorer.contains("-1.25% on 2026-12-19 costs $12.50", "2026-12-19"));
        assertTrue(EvaluationRuleScorer.contains("Date: 2026-12-19", "12"));
        assertTrue(EvaluationRuleScorer.contains("-1.25% on 2026-12-19 costs $12.50", "$12.50"));
        assertFalse(EvaluationRuleScorer.contains("-1.25%", "1.25%"));
        assertFalse(EvaluationRuleScorer.contains("+1.25%", "-1.25%"));
    }
    @Test void preservesDatesPercentagesAndNumberUnitSpacingUnderNfkc(){
        assertEquals("截至2026-12-19,税率为12.5%,金额为1,250.00元",EvaluationRuleScorer.normalize("截至2026-12-19，税率为１２.５％，金额为 1,250.00 元"));
        assertTrue(EvaluationRuleScorer.contains("截至2026-12-19，税率为１２.５％，金额为 1,250.00 元", "12.5%"));
        assertTrue(EvaluationRuleScorer.contains("金额为 1,250.00 元", "1,250.00元"));
        assertFalse(EvaluationRuleScorer.contains("金额为 1,250.00 元", "250.00元"));
    }
    @Test void contextOnlyTurnIsSkippedWithoutScoring(){
        var result=scorer.score(turn(false,null,null,List.of(),List.of(),List.of()),"anything",null,null,true,List.of());
        assertEquals(ScoreStatus.SKIPPED,result.status());assertNull(result.score());
    }
    @Test void technicalFailureCannotPassExpectedRefusal(){
        var result=scorer.score(turn(true,null,"REFUSE",List.of(),List.of(),List.of()),"",null,"REFUSE",false,List.of());
        assertEquals(ScoreStatus.ERROR,result.status());
    }
    @Test void routeAndBehaviorAreComparedAsStructuredValues(){
        var result=scorer.score(turn(true,ChatRoute.DOCUMENT,"ANSWER",List.of(),List.of(),List.of()),"answer","DOCUMENT","ANSWER",true,List.of());
        assertEquals(ScoreStatus.PASS,result.status());assertEquals(100.0,result.score());
    }
    @Test void missingRequiredKeywordFailsAndForbiddenLiteralFails(){
        var result=scorer.score(turn(true,null,null,List.of("17 minutes"),List.of("free"),List.of()),"Free access",null,"ANSWER",true,List.of());
        assertEquals(ScoreStatus.FAIL,result.status());
        assertTrue(result.details().stream().anyMatch(r->r.ruleCode().equals("REQUIRED_KEYWORD")&&r.result()==ScoreStatus.FAIL));
        assertTrue(result.details().stream().anyMatch(r->r.ruleCode().equals("FORBIDDEN_KEYWORD")&&r.result()==ScoreStatus.FAIL));
    }
    @Test void exactReferenceTextMismatchRequiresReviewRatherThanSemanticFail(){
        var base=turn(true,null,null,List.of(),List.of(),List.of());
        var expected=new TurnSnapshot(base.originalTurnId(),base.turnIndex(),base.question(),base.evaluationEnabled(),
                "The fee is 30.",base.expectedAnswerBehavior(),base.expectedRoute(),base.requiredKeywords(),
                base.forbiddenKeywords(),base.referenceFacts(),base.notes(),base.expectedSources());
        var result=scorer.score(expected,"The fee is thirty.",null,"ANSWER",true,List.of());
        assertEquals(ScoreStatus.REVIEW_REQUIRED,result.status());
        assertTrue(result.details().stream().anyMatch(r->r.ruleCode().equals("REFERENCE_EXACT_MATCH")&&!r.scored()));
    }
    @Test void missingScoringEvidenceNeverDefaultsToPass(){
        assertEquals(ScoreStatus.REVIEW_REQUIRED,scorer.score(turn(true,null,null,List.of(),List.of(),List.of()),"",null,"ANSWER",true,List.of()).status());
    }
    @Test void expectedSourceIsMatchedByStableDocumentVersionAndChunk(){
        var expectedSource=new ExpectedSourceView("source","doc-a","file.txt",VersionPolicy.FIXED,"ing-1",2,true,null);
        var expected=turn(true,null,null,List.of(),List.of(),List.of(expectedSource));
        var actual=List.of(new SourceMatch("doc-a","ing-1",2,"RETRIEVED",true,"STABLE_SOURCE_ID_MATCH",1),
                new SourceMatch("doc-a","ing-1",2,"CONTEXT",true,"STABLE_SOURCE_ID_MATCH",1),
                new SourceMatch("doc-a","ing-1",2,"CITED",false,"EXPECTED_SOURCE_NOT_FOUND",null));
        var result=scorer.score(expected,"answer",null,"ANSWER",true,actual);
        assertEquals(ScoreStatus.FAIL,result.status());
        assertTrue(result.details().stream().anyMatch(r->r.ruleCode().equals("EXPECTED_SOURCE_RETRIEVED")&&r.result()==ScoreStatus.PASS));
        assertTrue(result.details().stream().anyMatch(r->r.ruleCode().equals("EXPECTED_SOURCE_CITED")&&r.result()==ScoreStatus.FAIL));
    }
    @Test void answerBehaviorMismatchFailsDeterministically(){
        var result=scorer.score(turn(true,null,"REFUSE",List.of(),List.of(),List.of()),"A valid answer",null,"ANSWER",true,List.of());
        assertEquals(ScoreStatus.FAIL,result.status());
    }
    @Test void missingStructuredBehaviorNeedsReviewAndDoesNotPassAsRefusal(){
        var result=scorer.score(turn(true,null,"REFUSE",List.of(),List.of(),List.of()),"",null,"UNKNOWN",true,List.of());
        assertEquals(ScoreStatus.REVIEW_REQUIRED,result.status());
        assertTrue(result.details().stream().anyMatch(rule->rule.ruleCode().equals("EXPECTED_BEHAVIOR")
                &&rule.result()==ScoreStatus.REVIEW_REQUIRED));
    }
    @Test void reviewNeededConditionDoesNotInflateRuleScore(){
        var result=scorer.score(turn(true,null,null,List.of(),List.of(),List.of()),"same",null,"ANSWER",true,List.of());
        assertNull(result.score());
    }

    private TurnSnapshot turn(boolean enabled,ChatRoute route,String behavior,List<String> required,List<String> forbidden,List<ExpectedSourceView> sources){
        return new TurnSnapshot("turn-1",1,"Question",enabled,null,behavior,route==null?null:route.name(),required,forbidden,
                List.of(),"",sources);
    }
}
