package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounds policy size and numeric configuration accepted by the evaluation API. */
@Component
public class EvaluationPolicySettings {
    private final int maxDimensions;
    private final int maxNameCharacters;
    private final int maxConfigurationCharacters;
    private final double maxWeight;
    public EvaluationPolicySettings(@Value("${rag.evaluation.policies.max-dimensions:32}") int maxDimensions,
            @Value("${rag.evaluation.policies.max-name-characters:160}") int maxNameCharacters,
            @Value("${rag.evaluation.policies.max-configuration-characters:4096}") int maxConfigurationCharacters,
            @Value("${rag.evaluation.policies.max-weight:1000}") double maxWeight) {
        if(maxDimensions<1||maxDimensions>128||maxNameCharacters<1||maxNameCharacters>500
                ||maxConfigurationCharacters<2||maxConfigurationCharacters>65536||!Double.isFinite(maxWeight)||maxWeight<=0||maxWeight>100000)
            throw new IllegalArgumentException("Evaluation policy limits are invalid");
        this.maxDimensions=maxDimensions;this.maxNameCharacters=maxNameCharacters;
        this.maxConfigurationCharacters=maxConfigurationCharacters;this.maxWeight=maxWeight;
    }
    public int maxDimensions(){return maxDimensions;}public int maxNameCharacters(){return maxNameCharacters;}
    public int maxConfigurationCharacters(){return maxConfigurationCharacters;}public double maxWeight(){return maxWeight;}
}
