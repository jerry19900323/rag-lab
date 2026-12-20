package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static com.example.raglab.application.EvaluationTaskDtos.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class EvaluationEngineTest {
    @Test void registryContainsImplementedRuleAndRetrievalEvaluators() {
        EvaluationRuleScorer scorer=new EvaluationRuleScorer();EvaluationEngine engine=new EvaluationEngine(List.of(new EvaluationEngine.RuleBasedEvaluator(scorer),new EvaluationEngine.RetrievalEvaluator()));
        assertEquals(List.of("RETRIEVAL_METRICS","RULE_BASED"),engine.registry().stream().map(EvaluationEngine.EvaluatorDescriptor::code).sorted().toList());
        assertTrue(engine.registry().stream().filter(e->e.code().equals("RULE_BASED")).findFirst().orElseThrow().implemented());
    }
    @Test void duplicateEvaluatorCodesAreRejected() {
        EvaluationRuleScorer scorer=new EvaluationRuleScorer();assertThrows(IllegalStateException.class,()->new EvaluationEngine(List.of(new EvaluationEngine.RuleBasedEvaluator(scorer),new EvaluationEngine.RuleBasedEvaluator(scorer))));
    }
    @Test void ruleAdapterPreservesLegacyScoringAndFiltersConfiguredDimensions() {
        EvaluationRuleScorer scorer=new EvaluationRuleScorer();EvaluationEngine engine=new EvaluationEngine(List.of(new EvaluationEngine.RuleBasedEvaluator(scorer)));
        TurnSnapshot turn=new TurnSnapshot("t",1,"q",true,null,null,"DOCUMENT",List.of("ok"),List.of(),List.of(),null,List.of());
        var full=engine.evaluateRuleBased(turn,"ok", "DOCUMENT",null,true,List.of(),null);
        var filtered=engine.evaluateRuleBased(turn,"ok", "DOCUMENT",null,true,List.of(),List.of("ROUTE_MATCH"));
        assertEquals(ScoreStatus.PASS,full.status());
        assertEquals(1,filtered.details().size());
        assertEquals("EXPECTED_ROUTE",filtered.details().get(0).ruleCode());
    }
    @Test void onlyProvidersWithCurrentEvaluationChatAdapterSupportJudgePurposes() {
        for(ModelProvider provider:List.of(ModelProvider.CLOUDFLARE,ModelProvider.OPENAI,ModelProvider.DEEPSEEK,
                ModelProvider.DASHSCOPE,ModelProvider.ANTHROPIC,ModelProvider.GEMINI,ModelProvider.OLLAMA)) {
            boolean supported=List.of(ModelProvider.CLOUDFLARE,ModelProvider.OPENAI,ModelProvider.DEEPSEEK,ModelProvider.DASHSCOPE).contains(provider);
            assertEquals(supported,provider.supports(ModelPurpose.EVALUATION_JUDGE));
            assertEquals(supported,provider.supports(ModelPurpose.EVALUATION_GENERATION));
        }
    }
    @Test void retrievalEvaluatorCalculatesRecallAndReciprocalRankFromStableExpectedSourceMatches() {
        EvaluationEngine engine=new EvaluationEngine(List.of(new EvaluationEngine.RuleBasedEvaluator(new EvaluationRuleScorer()),new EvaluationEngine.RetrievalEvaluator()));
        var source=new com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceView("s","doc","file",com.example.raglab.application.EvaluationDatasetDtos.VersionPolicy.CURRENT,null,null,true,null);
        TurnSnapshot expected=new TurnSnapshot("t",1,"question",true,null,null,null,List.of(),List.of(),List.of(),null,List.of(source));
        var context=EvaluationEngine.EvaluationContext.minimal(expected,"answer",null,null,true,List.of(new SourceMatch("doc",null,null,"RETRIEVED",true,"matched",2)));
        var result=engine.evaluate("RETRIEVAL_METRICS",context,java.util.Map.of());
        assertEquals(2,result.dimensions().size());
        assertEquals(1.0,result.dimensions().get(0).normalizedScore());
        assertEquals(0.5,result.dimensions().get(1).normalizedScore());
    }
    @Test void reviewAndErrorObservationsNeverContributeTheirScoreToAggregation() {
        for(ScoreStatus status:List.of(ScoreStatus.REVIEW_REQUIRED,ScoreStatus.ERROR,ScoreStatus.SKIPPED,ScoreStatus.NOT_APPLICABLE)){
            var observation=new EvaluationEngine.DimensionObservation("ANSWER_CORRECTNESS",4.0,1.0,null,null,status,"uncertain",1L,null,null,null,null);
            assertFalse(observation.aggregationApplicable(),status.name());
        }
        var failed=new EvaluationEngine.DimensionObservation("ANSWER_CORRECTNESS",1.0,0.25,null,null,ScoreStatus.FAIL,"wrong",1L,null,null,null,null);
        assertTrue(failed.aggregationApplicable());
    }
}
