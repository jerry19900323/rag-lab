package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvaluationSemanticEvaluatorTest {
    @Test void computesCosineAndKeepsRawAndNormalizedScales() {
        EmbeddingService service=mock(EmbeddingService.class);
        EmbeddingService.SearchSession session=new EmbeddingService.SearchSession(){public boolean configured(){return true;}public String modelKey(){return "ollama:model-v1";}public ModelProvider provider(){return ModelProvider.CLOUDFLARE;}public List<Float> embed(String text){return text.equals("reference")?List.of(1f,0f):List.of(0f,1f);}};
        when(service.openSearchSession()).thenReturn(session);
        EvaluationSemanticEvaluator evaluator=new EvaluationSemanticEvaluator(service,new EvaluationScoringSettings(true));
        var context=context("reference","answer","org-a");
        var result=evaluator.evaluate(context,Map.of());
        var dimension=result.dimensions().get(0);
        assertEquals(0.0,dimension.rawScore(),1e-9);
        assertEquals(0.5,dimension.normalizedScore(),1e-9);
        assertEquals(EvaluationTaskDtos.ScoreStatus.PASS,dimension.status());
    }

    @Test void cachesSameTextWithinTenantAndModelButSeparatesTenant() {
        EmbeddingService service=mock(EmbeddingService.class);java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
        EmbeddingService.SearchSession session=new EmbeddingService.SearchSession(){public boolean configured(){return true;}public String modelKey(){return "local:v1";}public ModelProvider provider(){return ModelProvider.CLOUDFLARE;}public List<Float> embed(String text){calls.incrementAndGet();return List.of(1f,2f);}};
        when(service.openSearchSession()).thenReturn(session);EvaluationSemanticEvaluator evaluator=new EvaluationSemanticEvaluator(service,new EvaluationScoringSettings(true));
        evaluator.evaluate(context("same","answer","org-a"),Map.of());evaluator.evaluate(context("same","answer","org-a"),Map.of());
        evaluator.evaluate(context("same","answer","org-b"),Map.of());
        assertEquals(4,calls.get());
    }

    @Test void rejectsZeroVectorsAndDifferentDimensions() {
        assertThrows(IllegalArgumentException.class,()->EvaluationSemanticEvaluator.cosine(List.of(0f,0f),List.of(1f,0f)));
        assertThrows(IllegalArgumentException.class,()->EvaluationSemanticEvaluator.cosine(List.of(1f),List.of(1f,2f)));
        assertThrows(IllegalArgumentException.class,()->EvaluationSemanticEvaluator.cosine(List.of(Float.NaN),List.of(1f)));
    }

    private EvaluationEngine.EvaluationContext context(String reference,String answer,String institution){
        var turn=new EvaluationTaskDtos.TurnSnapshot("turn",1,"question",true,reference,"ANSWER",null,List.of(),List.of(),List.of(),null,List.of());
        return new EvaluationEngine.EvaluationContext(null,null,null,turn,List.of(),"question",null,answer,"DOCUMENT","ANSWER",true,List.of(),List.of(),List.of(),List.of(),Map.of(),Map.of(),null,null,null,null,Map.of("institutionId",institution,"externalEvaluationDataAuthorized",true),Map.of(),null);
    }
}
