package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounded settings for optional evaluation-only model data transfer and scoring requests. */
@Component
public class EvaluationScoringSettings {
    @Value("${rag.evaluation.models.allow-external-data:false}") private boolean externalDataAllowed;
    @Value("${rag.evaluation.scoring.max-judge-calls-per-task:500}") private int maxJudgeCallsPerTask=500;
    @Value("${rag.evaluation.scoring.max-embedding-calls-per-task:1000}") private int maxEmbeddingCallsPerTask=1000;
    @Value("${rag.evaluation.scoring.judge-output-tokens:2048}") private int judgeOutputTokens=2048;
    @Value("${rag.evaluation.scoring.judge-input-characters:60000}") private int judgeInputCharacters=60000;
    @Value("${rag.evaluation.scoring.judge-input-token-budget:24000}") private int judgeInputTokenBudget=24000;
    @Value("${rag.evaluation.scoring.embedding-input-characters:12000}") private int embeddingInputCharacters=12000;
    @Value("${rag.evaluation.scoring.max-source-windows:20}") private int maxSourceWindows=20;
    @Value("${rag.evaluation.scoring.judge-timeout:90s}") private java.time.Duration judgeTimeout=java.time.Duration.ofSeconds(90);

    public EvaluationScoringSettings() {}
    public EvaluationScoringSettings(boolean externalDataAllowed){this.externalDataAllowed=externalDataAllowed;}

    public boolean externalDataAllowed(){return externalDataAllowed;}
    public int maxJudgeCallsPerTask(){return maxJudgeCallsPerTask;}
    public int maxEmbeddingCallsPerTask(){return maxEmbeddingCallsPerTask;}
    public int judgeOutputTokens(){return judgeOutputTokens;}
    public int judgeInputCharacters(){return judgeInputCharacters;}
    public int judgeInputTokenBudget(){return judgeInputTokenBudget;}
    public int embeddingInputCharacters(){return embeddingInputCharacters;}
    public int maxSourceWindows(){return maxSourceWindows;}
    public java.time.Duration judgeTimeout(){return judgeTimeout;}
}
