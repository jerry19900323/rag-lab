package com.example.raglab.application;

import static com.example.raglab.application.EvaluationTaskDtos.*;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceView;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Coordinates registered evaluators and keeps metric calculation separate from aggregation. */
@Component
public class EvaluationEngine {
    private final Map<String,Evaluator> evaluators;
    public EvaluationEngine(List<Evaluator> evaluators) {
        Map<String,Evaluator> unique=new LinkedHashMap<>();
        for(Evaluator evaluator:evaluators)if(unique.putIfAbsent(evaluator.code(),evaluator)!=null)
            throw new IllegalStateException("Duplicate evaluator code: "+evaluator.code());
        this.evaluators=Map.copyOf(unique);
    }
    public List<EvaluatorDescriptor> registry(){return evaluators.values().stream().map(Evaluator::descriptor).toList();}
    public EvaluationRuleScorer.ScoringResult evaluateRuleBased(TurnSnapshot expected,String answer,String route,
            String behavior,boolean technicalSuccess,List<SourceMatch> sources,List<String> enabledDimensions){
        EvaluationContext context=EvaluationContext.minimal(expected,answer,route,behavior,technicalSuccess,sources);
        return evaluateRuleBased(context,enabledDimensions);
    }
    public EvaluationRuleScorer.ScoringResult evaluateRuleBased(EvaluationContext context,List<String> enabledDimensions){
        Evaluator evaluator=requireEvaluator("RULE_BASED");EvaluatorOutput output=evaluator.evaluate(context,Map.of());
        EvaluationRuleScorer.ScoringResult raw=output.ruleResult();if(enabledDimensions==null||enabledDimensions.isEmpty())return raw;
        List<RuleResult> selected=raw.details().stream().filter(rule->enabledDimensions.contains(dimensionFor(rule.ruleCode()))).toList();
        if(raw.status()==ScoreStatus.ERROR||raw.status()==ScoreStatus.SKIPPED)return new EvaluationRuleScorer.ScoringResult(raw.status(),null,raw.details());
        boolean failed=selected.stream().anyMatch(rule->rule.scored()&&rule.result()==ScoreStatus.FAIL);
        boolean review=selected.stream().anyMatch(rule->rule.result()==ScoreStatus.REVIEW_REQUIRED);
        boolean scored=selected.stream().anyMatch(RuleResult::scored);
        long passed=selected.stream().filter(rule->rule.scored()&&rule.result()==ScoreStatus.PASS).count();
        long denominator=selected.stream().filter(RuleResult::scored).count();
        ScoreStatus status=failed?ScoreStatus.FAIL:review||!scored?ScoreStatus.REVIEW_REQUIRED:ScoreStatus.PASS;
        return new EvaluationRuleScorer.ScoringResult(status,denominator==0?null:100.0*passed/denominator,selected);
    }
    public EvaluatorOutput evaluate(String evaluatorCode,EvaluationContext context,Map<String,Object> configuration){
        Evaluator evaluator=requireEvaluator(evaluatorCode);
        if(!evaluator.descriptor().implemented())throw new IllegalStateException("Evaluator is not implemented: "+evaluatorCode);
        List<String> issues=validateConfiguration(evaluatorCode,configuration);
        if(!issues.isEmpty())throw new IllegalArgumentException("Invalid evaluator configuration: "+String.join(",",issues));
        return evaluator.evaluate(context,configuration==null?Map.of():Map.copyOf(configuration));
    }
    public List<String> validateConfiguration(String evaluatorCode,Map<String,Object> configuration){return requireEvaluator(evaluatorCode).validateConfiguration(configuration==null?Map.of():configuration);}
    private Evaluator requireEvaluator(String code){Evaluator evaluator=evaluators.get(code);if(evaluator==null)throw new IllegalArgumentException("Evaluator is not registered: "+code);if(!evaluator.descriptor().implemented())throw new IllegalStateException("Evaluator is unavailable: "+code);return evaluator;}
    public static String dimensionFor(String ruleCode){return switch(ruleCode){
        case "EXPECTED_ROUTE"->"ROUTE_MATCH";case "EXPECTED_BEHAVIOR"->"ANSWER_BEHAVIOR";
        case "REQUIRED_KEYWORD","FORBIDDEN_KEYWORD"->"KEYWORD_MATCH";
        case "EXPECTED_SOURCE_RETRIEVED"->"RETRIEVAL_RECALL";case "EXPECTED_SOURCE_CONTEXT"->"SOURCE_MATCH";
        case "EXPECTED_SOURCE_CITED"->"CITATION_ACCURACY";
        case "REFERENCE_EXACT_MATCH","REFERENCE_FACT_VALUE","REFERENCE_FACT"->"ANSWER_CORRECTNESS";
        default->"UNMAPPED";};}

    public interface Evaluator {
        String code(); EvaluatorDescriptor descriptor();
        default List<String> validateConfiguration(Map<String,Object> configuration){return List.of();}
        EvaluatorOutput evaluate(EvaluationContext context,Map<String,Object> configuration);
    }
    public record EvaluationContext(TaskSnapshot taskSnapshot,Long datasetRevision,CaseSnapshot caseSnapshot,
            TurnSnapshot expected,List<Map<String,Object>> priorTurns,String rawQuestion,String rewrittenQuestion,
            String actualAnswer,String actualRoute,String actualBehavior,boolean technicalSuccess,
            List<Map<String,Object>> retrievedSources,List<Map<String,Object>> contextSources,
            List<Map<String,Object>> citedSources,List<SourceMatch> sourceMatches,
            Map<String,Object> evidenceReview,Map<String,Object> modelUsage,Long durationMs,Long firstTokenMs,
            Long promptTokens,Long completionTokens,Map<String,Object> permissionContext,
            Map<String,Object> executionDiagnostics,EvaluationEvidenceReader evidenceReader) {
        public EvaluationContext {priorTurns=priorTurns==null?List.of():List.copyOf(priorTurns);retrievedSources=retrievedSources==null?List.of():List.copyOf(retrievedSources);contextSources=contextSources==null?List.of():List.copyOf(contextSources);citedSources=citedSources==null?List.of():List.copyOf(citedSources);sourceMatches=sourceMatches==null?List.of():List.copyOf(sourceMatches);evidenceReview=evidenceReview==null?Map.of():Map.copyOf(evidenceReview);modelUsage=modelUsage==null?Map.of():Map.copyOf(modelUsage);permissionContext=permissionContext==null?Map.of():Map.copyOf(permissionContext);executionDiagnostics=executionDiagnostics==null?Map.of():Map.copyOf(executionDiagnostics);}
        public static EvaluationContext minimal(TurnSnapshot expected,String answer,String route,String behavior,boolean success,List<SourceMatch> sources){return new EvaluationContext(null,null,null,expected,List.of(),expected==null?null:expected.question(),null,answer,route,behavior,success,List.of(),List.of(),List.of(),sources,Map.of(),Map.of(),null,null,null,null,Map.of("externalEvaluationDataAuthorized",false),Map.of(),null);}
    }
    @FunctionalInterface public interface EvaluationEvidenceReader { java.util.Optional<String> read(String documentId,String ingestionId,Integer chunkIndex); }
    public record EvaluatorOutput(EvaluationRuleScorer.ScoringResult ruleResult,List<DimensionObservation> dimensions){
        public EvaluatorOutput{dimensions=dimensions==null?List.of():List.copyOf(dimensions);}
    }
    public record DimensionObservation(String dimensionCode,Double rawScore,Double normalizedScore,
            Object expectedValue,Object actualValue,ScoreStatus status,String reason,Long durationMs,
            String modelProvider,String modelId,Long promptTokens,Long completionTokens){
        public boolean aggregationApplicable(){return (status==ScoreStatus.PASS||status==ScoreStatus.FAIL)&&normalizedScore!=null;}
    }
    public record EvaluatorDescriptor(String code,String type,String version,List<String> dimensions,
            List<String> requiredInputs,Map<String,String> configurationSchema,boolean requiresModel,
            ModelPurpose requiredPurpose,boolean implemented,String unavailableReason){}

    @Component
    public static class RuleBasedEvaluator implements Evaluator {
        private final EvaluationRuleScorer scorer;
        public RuleBasedEvaluator(EvaluationRuleScorer scorer){this.scorer=scorer;}
        @Override public String code(){return "RULE_BASED";}
        @Override public EvaluatorDescriptor descriptor(){return new EvaluatorDescriptor(code(),"RULE","RULE_BASED_V1",List.of("ANSWER_CORRECTNESS","ANSWER_BEHAVIOR","SOURCE_MATCH","CITATION_ACCURACY","ROUTE_MATCH","KEYWORD_MATCH","RETRIEVAL_RECALL"),List.of("turnSnapshot","actualAnswer","actualRoute","expectedSources","actualSources"),Map.of(),false,null,true,null);}
        @Override public EvaluatorOutput evaluate(EvaluationContext c,Map<String,Object> config){
            var result=scorer.score(c.expected(),c.actualAnswer(),c.actualRoute(),c.actualBehavior(),c.technicalSuccess(),c.sourceMatches());
            Map<String,List<RuleResult>> grouped=result.details().stream().collect(java.util.stream.Collectors.groupingBy(r->dimensionFor(r.ruleCode())));
            List<DimensionObservation> dimensions=grouped.entrySet().stream().map(entry->{long denominator=entry.getValue().stream().filter(RuleResult::scored).count();long pass=entry.getValue().stream().filter(r->r.scored()&&r.result()==ScoreStatus.PASS).count();Double normalized=denominator==0?null:(double)pass/denominator;return new DimensionObservation(entry.getKey(),normalized,normalized,null,entry.getValue().stream().map(RuleResult::actualValue).toList(),entry.getValue().stream().anyMatch(r->r.result()==ScoreStatus.FAIL)?ScoreStatus.FAIL:entry.getValue().stream().anyMatch(r->r.result()==ScoreStatus.REVIEW_REQUIRED)?ScoreStatus.REVIEW_REQUIRED:ScoreStatus.PASS,"Deterministic rule aggregation",null,null,null,null,null);}).toList();
            return new EvaluatorOutput(result,dimensions);
        }
    }

    @Component
    public static class RetrievalEvaluator implements Evaluator {
        @Override public String code(){return "RETRIEVAL_METRICS";}
        @Override public EvaluatorDescriptor descriptor(){return new EvaluatorDescriptor(code(),"RETRIEVAL","RETRIEVAL_V1",List.of("RETRIEVAL_RECALL","MRR"),List.of("expectedSources","retrievedSources"),Map.of(),false,null,true,null);}
        @Override public EvaluatorOutput evaluate(EvaluationContext context,Map<String,Object> config){
            List<ExpectedSourceView> expected=context.expected()==null?List.of():context.expected().expectedSources();
            if(expected.isEmpty())return new EvaluatorOutput(new EvaluationRuleScorer.ScoringResult(ScoreStatus.REVIEW_REQUIRED,null,List.of()),List.of(new DimensionObservation("RETRIEVAL_RECALL",null,null,null,null,ScoreStatus.NOT_APPLICABLE,"Expected sources are not configured",null,null,null,null,null)));
            List<SourceMatch> retrieved=context.sourceMatches().stream().filter(s->"RETRIEVED".equals(s.stage())&&s.matched()).toList();long hits=retrieved.stream().map(s->s.documentId()+"|"+s.ingestionId()+"|"+s.chunkIndex()).distinct().count();
            double recall=Math.min(1.0,(double)hits/expected.size());Integer rank=retrieved.stream().map(SourceMatch::rank).filter(java.util.Objects::nonNull).min(Integer::compareTo).orElse(null);double mrr=rank==null?0.0:1.0/rank;
            List<DimensionObservation> dimensions=List.of(new DimensionObservation("RETRIEVAL_RECALL",recall,recall,expected.size(),hits,ScoreStatus.PASS,"Expected-source recall from retrieved candidates",null,null,null,null,null),new DimensionObservation("MRR",mrr,mrr,null,rank,ScoreStatus.PASS,"Reciprocal rank of first expected source",null,null,null,null,null));
            return new EvaluatorOutput(new EvaluationRuleScorer.ScoringResult(ScoreStatus.PASS,recall*100,List.of()),dimensions);
        }
    }

    public record DimensionDescriptor(String code,String name,String description,String evaluatorType,
            String dataType,Double minimum,Double maximum,String direction,boolean supportsWeight,
            boolean supportsThreshold,boolean supportsHardGate,List<String> requiredInputs,
            boolean implemented,String availability,String unavailableReason,
            Double normalizedMinimum,Double normalizedMaximum){}
}
