package com.example.raglab.application;

import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Aggregates only normalized, applicable quality dimensions and preserves mandatory gates. */
@Component
public class EvaluationPolicyAggregator {
    public Result aggregate(String mode,String missingPolicy,Double overallThreshold,List<DimensionValue> dimensions) {
        if(dimensions==null||dimensions.isEmpty())return new Result(null,"REVIEW_REQUIRED",0,0,List.of(),"NO_APPLICABLE_DIMENSIONS");
        List<DimensionValue> applicable=dimensions.stream().filter(DimensionValue::applicable).toList();
        List<String> reasons=new ArrayList<>();double weighted=0,weightTotal=0;boolean hardFailure=false,requiredMissing=false,anyFailure=false;
        for(DimensionValue d:dimensions){
            if(!d.applicable()||d.normalizedScore()==null){if("REQUIRE_ALL".equals(missingPolicy)){requiredMissing=true;reasons.add(d.code()+(d.required()?":REQUIRED_METRIC_MISSING":":METRIC_MISSING"));}continue;}
            double value=d.normalizedScore();if(value<0||value>1||!Double.isFinite(value))throw new IllegalArgumentException("Dimension score must be normalized to [0,1]");
            if(d.hardGate()&&d.threshold()!=null&&value<d.threshold()){hardFailure=true;reasons.add(d.code()+":HARD_GATE_FAILED");}
            if(d.threshold()!=null&&value<d.threshold())anyFailure=true;
            if(d.weight()>0){weighted+=value*d.weight();weightTotal+=d.weight();}
        }
        if(weightTotal==0)return new Result(null,hardFailure?"FAIL":"REVIEW_REQUIRED",0,0,List.copyOf(reasons),"NO_WEIGHTED_METRICS");
        double score=weighted/weightTotal;String status;
        if(hardFailure)status="FAIL";else if(requiredMissing)status="REVIEW_REQUIRED";
        else if("RULE_ONLY".equals(mode))status=anyFailure?"FAIL":"PASS";
        else if(overallThreshold==null)status="REVIEW_REQUIRED";
        else status=score<overallThreshold?"FAIL":"PASS";
        return new Result(score,status,weighted,weightTotal,List.copyOf(reasons),"HARD_GATE_AND_CONFIGURED_AGGREGATION");
    }
    public record DimensionValue(String code,Double normalizedScore,double weight,Double threshold,
            boolean required,boolean hardGate,boolean applicable) {}
    public record Result(Double normalizedScore,String status,double weightedNumerator,double weightDenominator,
            List<String> reasons,String decisionCode) {}
}
