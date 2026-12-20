package com.example.raglab.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Computes embedding similarities only; similarity is not a correctness probability. */
@Component
public final class EvaluationSemanticEvaluator implements EvaluationEngine.Evaluator {
    private static final int CACHE_CAPACITY=256;
    private final EmbeddingService embeddings;
    private final EvaluationScoringSettings settings;
    private final EvaluationModelCallLimiter limiter;
    private final Map<String,CacheEntry> cache=java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(CACHE_CAPACITY,0.75f,true){@Override protected boolean removeEldestEntry(Map.Entry<String,CacheEntry> eldest){return size()>CACHE_CAPACITY;}});
    private final java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.CompletableFuture<List<Float>>> inFlight=new java.util.concurrent.ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public EvaluationSemanticEvaluator(EmbeddingService embeddings,EvaluationScoringSettings settings,EvaluationModelCallLimiter limiter){this.embeddings=embeddings;this.settings=settings;this.limiter=limiter;}
    public EvaluationSemanticEvaluator(EmbeddingService embeddings,EvaluationScoringSettings settings){this(embeddings,settings,new EvaluationModelCallLimiter(2));}
    public EvaluationSemanticEvaluator(EmbeddingService embeddings){this(embeddings,new EvaluationScoringSettings());}
    @Override public String code(){return "EMBEDDING_SIMILARITY";}
    @Override public EvaluationEngine.EvaluatorDescriptor descriptor(){return new EvaluationEngine.EvaluatorDescriptor(code(),"SEMANTIC","EMBEDDING_SIMILARITY_V1",List.of("SEMANTIC_SIMILARITY","QUESTION_ANSWER_SIMILARITY"),List.of("actualAnswer","referenceAnswerOrQuestion"),Map.of("mode","REFERENCE_ANSWER|QUESTION_ANSWER"),true,ModelPurpose.EMBEDDING,true,null);}
    @Override public List<String> validateConfiguration(Map<String,Object> configuration){Object mode=configuration.getOrDefault("mode","REFERENCE_ANSWER");return List.of("REFERENCE_ANSWER","QUESTION_ANSWER").contains(String.valueOf(mode))?List.of():List.of("INVALID_MODE");}
    @Override public EvaluationEngine.EvaluatorOutput evaluate(EvaluationEngine.EvaluationContext c,Map<String,Object> config){
        String mode=String.valueOf(config.getOrDefault("mode","REFERENCE_ANSWER"));
        String left="QUESTION_ANSWER".equals(mode)?c.rawQuestion():c.expected()==null?null:c.expected().referenceAnswer();
        String right=c.actualAnswer();String dimension="QUESTION_ANSWER".equals(mode)?"QUESTION_ANSWER_SIMILARITY":"SEMANTIC_SIMILARITY";
        if(left==null||left.isBlank()||right==null||right.isBlank())return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.NOT_APPLICABLE,"REFERENCE_OR_ANSWER_MISSING",null);
        if(left.length()>settings.embeddingInputCharacters()||right.length()>settings.embeddingInputCharacters())return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"INPUT_LIMIT_EXCEEDED_NO_TRUNCATION",null);
        long started=System.nanoTime();boolean acquired=false;
        try {
            acquired=limiter.tryAcquire();if(!acquired)return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"EVALUATION_MODEL_CONCURRENCY_LIMIT",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            EmbeddingService.SearchSession session=embeddings.openSearchSession();
            if(!session.configured())return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"EMBEDDING_MODEL_NOT_CONFIGURED",null);
            if(session.modelKey()==null||session.modelKey().isBlank())return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"EMBEDDING_MODEL_ID_UNAVAILABLE",null);
            if(session.provider()!=ModelProvider.OLLAMA&&(!settings.externalDataAllowed()||!Boolean.TRUE.equals(c.permissionContext().get("externalEvaluationDataAuthorized"))))return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"EXTERNAL_EVALUATION_DATA_DISABLED",null);
            String modelKey=session.modelKey();String scope=String.valueOf(c.permissionContext().getOrDefault("institutionId","unknown"));
            VectorResult a=vector(scope,modelKey,left,session),b=vector(scope,modelKey,right,session);
            double cosine=cosine(a.vector(),b.vector());double normalized=(cosine+1d)/2d;
            Map<String,Object> diagnostic=Map.of("meaning","text-vector proximity, not correctness probability","normalizationFormula","(cosine+1)/2","scoringCallCount",(a.cached()?0:1)+(b.cached()?0:1),"cacheHitCount",(a.cached()?1:0)+(b.cached()?1:0));
            return new EvaluationEngine.EvaluatorOutput(new EvaluationRuleScorer.ScoringResult(EvaluationTaskDtos.ScoreStatus.PASS,normalized*100,List.of()),List.of(new EvaluationEngine.DimensionObservation(dimension,cosine,normalized,null,diagnostic,EvaluationTaskDtos.ScoreStatus.PASS,"COSINE_SIMILARITY_ONLY_NOT_ACCURACY",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),session.provider()==null?null:session.provider().name(),modelKey,null,null)));
        } catch(RuntimeException ex){return result(dimension,null,null,EvaluationTaskDtos.ScoreStatus.ERROR,"EMBEDDING_SCORING_FAILED:"+ex.getClass().getSimpleName(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));}
        finally{if(acquired)limiter.release();}
    }
    private VectorResult vector(String institution,String model,String text,EmbeddingService.SearchSession session){String key=digest(institution+"\n"+model+"\nRAW_TEXT_V1\n"+text);CacheEntry existing=cache.get(key);if(existing!=null&&System.currentTimeMillis()-existing.createdAt()<900_000)return new VectorResult(existing.vector(),true);java.util.concurrent.CompletableFuture<List<Float>> mine=new java.util.concurrent.CompletableFuture<>();java.util.concurrent.CompletableFuture<List<Float>> active=inFlight.putIfAbsent(key,mine);if(active!=null){try{return new VectorResult(active.join(),true);}catch(java.util.concurrent.CompletionException failure){throw failure.getCause() instanceof RuntimeException runtime?runtime:failure;}}try{List<Float> value=List.copyOf(session.embed(text));cache.put(key,new CacheEntry(value,System.currentTimeMillis()));mine.complete(value);return new VectorResult(value,false);}catch(RuntimeException failure){mine.completeExceptionally(failure);throw failure;}finally{inFlight.remove(key,mine);}}
    static double cosine(List<Float> a,List<Float> b){if(a==null||b==null||a.isEmpty()||a.size()!=b.size())throw new IllegalArgumentException("Vector dimensions do not match");double dot=0,aa=0,bb=0;for(int i=0;i<a.size();i++){double x=a.get(i),y=b.get(i);if(!Double.isFinite(x)||!Double.isFinite(y))throw new IllegalArgumentException("Non-finite vector value");dot+=x*y;aa+=x*x;bb+=y*y;}if(aa==0||bb==0)throw new IllegalArgumentException("Zero vector");double result=dot/(Math.sqrt(aa)*Math.sqrt(bb));if(!Double.isFinite(result))throw new IllegalArgumentException("Invalid cosine similarity");return Math.max(-1,Math.min(1,result));}
    private EvaluationEngine.EvaluatorOutput result(String code,Double raw,Double normalized,EvaluationTaskDtos.ScoreStatus status,String reason,Long duration){var d=new EvaluationEngine.DimensionObservation(code,raw,normalized,null,null,status,reason,duration,null,null,null,null);return new EvaluationEngine.EvaluatorOutput(new EvaluationRuleScorer.ScoringResult(status,normalized==null?null:normalized*100,List.of()),List.of(d));}
    private static String digest(String value){try{return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception ex){throw new IllegalStateException(ex);}}
    private record CacheEntry(List<Float> vector,long createdAt){}
    private record VectorResult(List<Float> vector,boolean cached){}
}
