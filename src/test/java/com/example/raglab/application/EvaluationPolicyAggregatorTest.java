package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvaluationPolicyAggregatorTest {
    private final EvaluationPolicyAggregator aggregator=new EvaluationPolicyAggregator();
    @Test void weightedFormulaUsesApplicableMetricsOnly() {
        var result=aggregator.aggregate("WEIGHTED","IGNORE_OPTIONAL",0.75,List.of(
                new EvaluationPolicyAggregator.DimensionValue("a",1.0,3,0.8,true,false,true),
                new EvaluationPolicyAggregator.DimensionValue("b",0.5,1,0.4,false,false,true),
                new EvaluationPolicyAggregator.DimensionValue("c",null,4,null,false,false,false)));
        assertEquals(0.875,result.normalizedScore(),0.000001);
        assertEquals("PASS",result.status());
        assertEquals(4,result.weightDenominator());
    }
    @Test void hardGateCannotBeCoveredByHighOverallScore() {
        var result=aggregator.aggregate("WEIGHTED","IGNORE_OPTIONAL",0.5,List.of(
                new EvaluationPolicyAggregator.DimensionValue("quality",1.0,20,null,false,false,true),
                new EvaluationPolicyAggregator.DimensionValue("citation",0.0,1,1.0,true,true,true)));
        assertEquals("FAIL",result.status());
    }
    @Test void missingRequiredMetricNeedsReviewAndNoMetricNeverPasses() {
        var missing=aggregator.aggregate("WEIGHTED","REQUIRE_ALL",0.5,List.of(
                new EvaluationPolicyAggregator.DimensionValue("required",null,1,0.5,true,false,false)));
        assertEquals("REVIEW_REQUIRED",missing.status());
        var empty=aggregator.aggregate("WEIGHTED","IGNORE_OPTIONAL",0.5,List.of());
        assertNull(empty.normalizedScore());assertEquals("REVIEW_REQUIRED",empty.status());
    }
    @Test void invalidNormalizedValuesAreRejected() {
        assertThrows(IllegalArgumentException.class,()->aggregator.aggregate("WEIGHTED","IGNORE_OPTIONAL",0.5,
                List.of(new EvaluationPolicyAggregator.DimensionValue("x",1.1,1,null,false,false,true))));
    }
}
