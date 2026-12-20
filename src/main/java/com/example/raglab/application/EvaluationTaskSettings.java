package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounded resource limits for asynchronous evaluation execution. */
@Component
public class EvaluationTaskSettings {
    private final int workers;
    private final int queueCapacity;
    private final int maxActiveTasks;
    private final int defaultConcurrency;
    private final int maxConcurrency;
    private final int maxTaskCases;
    private final int maxConcurrentCases;

    public EvaluationTaskSettings(@Value("${rag.evaluation.tasks.worker-threads:2}") int workers,
            @Value("${rag.evaluation.tasks.queue-capacity:8}") int queueCapacity,
            @Value("${rag.evaluation.tasks.max-active:2}") int maxActiveTasks,
            @Value("${rag.evaluation.tasks.default-concurrency:1}") int defaultConcurrency,
            @Value("${rag.evaluation.tasks.max-concurrency:2}") int maxConcurrency,
            @Value("${rag.evaluation.tasks.max-cases:200}") int maxTaskCases,
            @Value("${rag.evaluation.tasks.max-concurrent-cases:2}") int maxConcurrentCases) {
        if (workers < 1 || workers > 8 || queueCapacity < 1 || queueCapacity > 100
                || maxActiveTasks < 1 || maxActiveTasks > workers + queueCapacity
                || defaultConcurrency < 1 || maxConcurrency < defaultConcurrency || maxConcurrency > 8
                || maxTaskCases < 1 || maxTaskCases > 2000 || maxConcurrentCases < 1 || maxConcurrentCases > 16)
            throw new IllegalArgumentException("Evaluation task resource limits are invalid");
        this.workers = workers;
        this.queueCapacity = queueCapacity;
        this.maxActiveTasks = maxActiveTasks;
        this.defaultConcurrency = defaultConcurrency;
        this.maxConcurrency = maxConcurrency;
        this.maxTaskCases = maxTaskCases;
        this.maxConcurrentCases=maxConcurrentCases;
    }

    public int workers() { return workers; }
    public int queueCapacity() { return queueCapacity; }
    public int maxActiveTasks() { return maxActiveTasks; }
    public int defaultConcurrency() { return defaultConcurrency; }
    public int maxConcurrency() { return maxConcurrency; }
    public int maxTaskCases() { return maxTaskCases; }
    public int maxConcurrentCases() { return maxConcurrentCases; }
}
