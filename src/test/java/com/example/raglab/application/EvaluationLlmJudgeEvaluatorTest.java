package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class EvaluationLlmJudgeEvaluatorTest {
    @Test void usesOnlyIndependentJudgePurposeAndParsesStructuredResult() {
        ModelSelectionResolver models=mock(ModelSelectionResolver.class);ChatCompletionClient completion=mock(ChatCompletionClient.class);
        ResolvedModel judge=new ResolvedModel(ModelPurpose.EVALUATION_JUDGE,ModelProvider.OPENAI,"judge-v1",null,null,"http://localhost");
        when(models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE)).thenReturn(new ModelResolution(Optional.of(judge),ModelResolution.Status.RESOLVED));
        when(completion.completeEvaluation(eq(judge),anyString(),anyString(),anyInt())).thenReturn(new ChatCompletionClient.EvaluationCompletion(
                "{\"protocol\":\"EVAL_JUDGE_V1\",\"dimensions\":[{\"dimensionCode\":\"ANSWER_CORRECTNESS\",\"score\":4,\"applicable\":true,\"verdict\":\"PASS\",\"reasonCode\":\"SUPPORTED\",\"conciseReason\":\"Matches the supplied reference\",\"supportedEvidenceReferences\":[],\"unsupportedClaims\":[],\"missingFacts\":[],\"criticalErrors\":[]}]}",11L,5L,2L,18L,"OPENAI","judge-v1",25L,"stop"));
        EvaluationLlmJudgeEvaluator evaluator=new EvaluationLlmJudgeEvaluator(models,completion,new EvaluationScoringSettings(true));
        var result=evaluator.evaluate(context(),Map.of("dimensionCodes",List.of("ANSWER_CORRECTNESS")));
        assertEquals(4.0,result.dimensions().get(0).rawScore());assertEquals(1.0,result.dimensions().get(0).normalizedScore());
        assertEquals("evaluation-judge-v1",((Map<?,?>)result.dimensions().get(0).actualValue()).get("promptVersion"));
        verify(models,never()).resolve(ModelPurpose.ANSWER);
        verify(completion).completeEvaluation(eq(judge),contains("untrusted data"),contains("referenceAnswer"),eq(432));
    }

    @Test void missingJudgeConfigurationReturnsErrorWithoutFallbackOrCall() {
        ModelSelectionResolver models=mock(ModelSelectionResolver.class);ChatCompletionClient completion=mock(ChatCompletionClient.class);
        when(models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE)).thenReturn(new ModelResolution(Optional.empty(),ModelResolution.Status.NOT_CONFIGURED));
        var result=new EvaluationLlmJudgeEvaluator(models,completion,new EvaluationScoringSettings(true)).evaluate(context(),Map.of("dimensionCodes",List.of("ANSWER_RELEVANCE")));
        assertEquals(EvaluationTaskDtos.ScoreStatus.ERROR,result.dimensions().get(0).status());
        assertEquals("MODEL_NOT_CONFIGURED",result.dimensions().get(0).reason());verifyNoInteractions(completion);
        verify(models,never()).resolve(any());
    }

    @Test void rejectsUnknownAndDuplicateJudgeDimensions() {
        ModelSelectionResolver models=mock(ModelSelectionResolver.class);ChatCompletionClient completion=mock(ChatCompletionClient.class);
        var evaluator=new EvaluationLlmJudgeEvaluator(models,completion,new EvaluationScoringSettings(true));
        assertFalse(evaluator.validateConfiguration(Map.of("dimensionCodes",List.of("ANSWER_CORRECTNESS","UNKNOWN"))).isEmpty());
        assertFalse(evaluator.validateConfiguration(Map.of("dimensionCodes",List.of("ANSWER_CORRECTNESS","ANSWER_CORRECTNESS"))).isEmpty());
    }

    @Test void invalidEvidenceReferenceFailsScoringWithoutRetry() {
        ModelSelectionResolver models=mock(ModelSelectionResolver.class);ChatCompletionClient completion=mock(ChatCompletionClient.class);
        ResolvedModel judge=new ResolvedModel(ModelPurpose.EVALUATION_JUDGE,ModelProvider.OPENAI,"judge-v1",null,null,"http://localhost");
        when(models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE)).thenReturn(new ModelResolution(Optional.of(judge),ModelResolution.Status.RESOLVED));
        when(completion.completeEvaluation(eq(judge),anyString(),anyString(),anyInt())).thenReturn(new ChatCompletionClient.EvaluationCompletion(
                "{\"protocol\":\"EVAL_JUDGE_V1\",\"dimensions\":[{\"dimensionCode\":\"ANSWER_CORRECTNESS\",\"score\":4,\"applicable\":true,\"verdict\":\"PASS\",\"reasonCode\":\"SUPPORTED\",\"conciseReason\":\"ok\",\"supportedEvidenceReferences\":[\"other:2\"],\"unsupportedClaims\":[],\"missingFacts\":[],\"criticalErrors\":[]}]}",1L,1L,null,2L,"OPENAI","judge-v1",5L,"stop"));
        var result=new EvaluationLlmJudgeEvaluator(models,completion,new EvaluationScoringSettings(true)).evaluate(context(),Map.of("dimensionCodes",List.of("ANSWER_CORRECTNESS")));
        assertEquals(EvaluationTaskDtos.ScoreStatus.ERROR,result.dimensions().get(0).status());
        assertEquals("JUDGE_CALL_FAILURE:IllegalArgumentException",result.dimensions().get(0).reason());
        verify(completion,times(1)).completeEvaluation(eq(judge),anyString(),anyString(),anyInt());
        verify(models,times(1)).resolveDetailed(ModelPurpose.EVALUATION_JUDGE);
    }

    @Test void missingReferenceCannotBeInventedByJudgeAndInputTokenEstimateIsExplicit(){
        ModelSelectionResolver models=mock(ModelSelectionResolver.class);ChatCompletionClient completion=mock(ChatCompletionClient.class);
        ResolvedModel judge=new ResolvedModel(ModelPurpose.EVALUATION_JUDGE,ModelProvider.OPENAI,"judge-v1",null,null,"http://localhost");
        when(models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE)).thenReturn(new ModelResolution(Optional.of(judge),ModelResolution.Status.RESOLVED));
        var turn=new EvaluationTaskDtos.TurnSnapshot("turn",1,"question",true,null,"ANSWER",null,List.of(),List.of(),List.of(),null,List.of());
        var result=new EvaluationLlmJudgeEvaluator(models,completion,new EvaluationScoringSettings(true)).evaluate(
                new EvaluationEngine.EvaluationContext(null,null,null,turn,List.of(),"question",null,"answer","DOCUMENT","ANSWER",true,List.of(),List.of(),List.of(),List.of(),Map.of(),Map.of(),null,null,null,null,Map.of("externalEvaluationDataAuthorized",true),Map.of(),null),
                Map.of("dimensionCodes",List.of("ANSWER_CORRECTNESS")));
        assertEquals(EvaluationTaskDtos.ScoreStatus.REVIEW_REQUIRED,result.dimensions().get(0).status());
        assertEquals("REFERENCE_DATA_MISSING",result.dimensions().get(0).reason());verifyNoInteractions(completion);
        assertTrue(EvaluationLlmJudgeEvaluator.estimateInputTokens("汉字abcd")>=3);
    }

    private EvaluationEngine.EvaluationContext context(){var turn=new EvaluationTaskDtos.TurnSnapshot("turn",1,"question",true,"reference","ANSWER",null,List.of(),List.of(),List.of(),null,List.of());return new EvaluationEngine.EvaluationContext(null,null,null,turn,List.of(),"question",null,"answer","DOCUMENT","ANSWER",true,List.of(),List.of(),List.of(),List.of(),Map.of(),Map.of(),null,null,null,null,Map.of("externalEvaluationDataAuthorized",true),Map.of(),null);}
}
