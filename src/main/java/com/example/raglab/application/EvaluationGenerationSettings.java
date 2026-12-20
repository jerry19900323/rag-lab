package com.example.raglab.application;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounded controls for asynchronous evaluation-data generation. */
@Component
public class EvaluationGenerationSettings {
    private final int workers, queueCapacity, maxActive, maxTargetCases, maxChunks, chunksPerCall;
    private final int maxCalls, maxTokens, maxPromptCharacters, maxTaskTokenBudget;
    private final Duration callTimeout, taskTimeout;
    @Value("${rag.evaluation.generation.semantic-duplicate-check-enabled:false}") private boolean semanticDuplicateCheckEnabled;
    @Value("${rag.evaluation.generation.semantic-similarity-threshold:0.92}") private double semanticSimilarityThreshold;
    @Value("${rag.evaluation.generation.max-semantic-embedding-calls:500}") private int maxSemanticEmbeddingCalls;
    @Value("${rag.evaluation.generation.max-semantic-candidates:200}") private int maxSemanticCandidates;
    @Value("${rag.evaluation.generation.max-semantic-text-characters:12000}") private int maxSemanticTextCharacters;

    public EvaluationGenerationSettings(
            @Value("${rag.evaluation.generation.worker-threads:1}") int workers,
            @Value("${rag.evaluation.generation.queue-capacity:4}") int queueCapacity,
            @Value("${rag.evaluation.generation.max-active:2}") int maxActive,
            @Value("${rag.evaluation.generation.max-target-cases:100}") int maxTargetCases,
            @Value("${rag.evaluation.generation.max-chunks:200}") int maxChunks,
            @Value("${rag.evaluation.generation.chunks-per-call:4}") int chunksPerCall,
            @Value("${rag.evaluation.generation.max-model-calls:50}") int maxCalls,
            @Value("${rag.evaluation.generation.max-output-tokens:2048}") int maxTokens,
            @Value("${rag.evaluation.generation.max-prompt-characters:30000}") int maxPromptCharacters,
            @Value("${rag.evaluation.generation.max-task-token-budget:1000000}") int maxTaskTokenBudget,
            @Value("${rag.evaluation.generation.call-timeout:90s}") Duration callTimeout,
            @Value("${rag.evaluation.generation.task-timeout:30m}") Duration taskTimeout) {
        if (workers < 1 || workers > 4 || queueCapacity < 1 || queueCapacity > 32 || maxActive < 1
                || maxActive > workers + queueCapacity || maxTargetCases < 1 || maxTargetCases > 500
                || maxChunks < 1 || maxChunks > 1000 || chunksPerCall < 1 || chunksPerCall > 8
                || maxCalls < 1 || maxCalls > 250 || maxTokens < 256 || maxTokens > 8192
                || maxPromptCharacters < 2000 || maxPromptCharacters > 100000 || maxTaskTokenBudget < 10000
                || maxTaskTokenBudget > 10000000 || callTimeout == null
                || callTimeout.isNegative() || callTimeout.isZero() || callTimeout.compareTo(Duration.ofMinutes(5)) > 0
                || taskTimeout == null || taskTimeout.isNegative() || taskTimeout.isZero()
                || taskTimeout.compareTo(Duration.ofHours(2)) > 0)
            throw new IllegalArgumentException("Evaluation generation limits are outside supported ranges");
        this.workers=workers; this.queueCapacity=queueCapacity; this.maxActive=maxActive;
        this.maxTargetCases=maxTargetCases; this.maxChunks=maxChunks; this.chunksPerCall=chunksPerCall;
        this.maxCalls=maxCalls; this.maxTokens=maxTokens; this.maxPromptCharacters=maxPromptCharacters;this.maxTaskTokenBudget=maxTaskTokenBudget;
        this.callTimeout=callTimeout;this.taskTimeout=taskTimeout;
    }
    @jakarta.annotation.PostConstruct
    public void validateSemanticLimits(){if(!Double.isFinite(semanticSimilarityThreshold)||semanticSimilarityThreshold<0.5||semanticSimilarityThreshold>1.0||maxSemanticEmbeddingCalls<1||maxSemanticEmbeddingCalls>5000||maxSemanticCandidates<1||maxSemanticCandidates>2000||maxSemanticTextCharacters<100||maxSemanticTextCharacters>100000)throw new IllegalArgumentException("Evaluation semantic duplicate limits are outside supported ranges");}
    public int workers(){return workers;} public int queueCapacity(){return queueCapacity;}
    public int maxActive(){return maxActive;} public int maxTargetCases(){return maxTargetCases;}
    public int maxChunks(){return maxChunks;} public int chunksPerCall(){return chunksPerCall;}
    public int maxCalls(){return maxCalls;} public int maxTokens(){return maxTokens;}
    public int maxPromptCharacters(){return maxPromptCharacters;} public Duration callTimeout(){return callTimeout;}
    public int maxTaskTokenBudget(){return maxTaskTokenBudget;}
    public boolean semanticDuplicateCheckEnabled(){return semanticDuplicateCheckEnabled;}
    public double semanticSimilarityThreshold(){return semanticSimilarityThreshold;}
    public int maxSemanticEmbeddingCalls(){return maxSemanticEmbeddingCalls;}
    public int maxSemanticCandidates(){return maxSemanticCandidates;}
    public int maxSemanticTextCharacters(){return maxSemanticTextCharacters;}
    public Duration taskTimeout(){return taskTimeout;}
}
