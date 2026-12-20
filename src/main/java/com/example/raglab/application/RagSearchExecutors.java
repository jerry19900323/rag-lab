package com.example.raglab.application;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.slf4j.MDC;

/** 有界隔离 ES 检索与查询向量 I/O，避免在公共线程池中阻塞。 */
@Component
public class RagSearchExecutors {
    private final Executor elasticsearch;
    private final Executor queryEmbedding;
    private final ExecutorService elasticsearchService;
    private final ExecutorService queryEmbeddingService;
    private final Semaphore elasticsearchSlots;
    private final Semaphore queryEmbeddingSlots;

    @Autowired
    public RagSearchExecutors(
            @Value("${rag.search.elasticsearch-threads:4}") int elasticsearchThreads,
            @Value("${rag.search.elasticsearch-queue-capacity:64}") int elasticsearchQueueCapacity,
            @Value("${rag.search.embedding-threads:2}") int embeddingThreads,
            @Value("${rag.search.embedding-queue-capacity:32}") int embeddingQueueCapacity) {
        this.elasticsearchService = boundedPool("rag-search-es", elasticsearchThreads,
                elasticsearchQueueCapacity);
        this.queryEmbeddingService = boundedPool("rag-search-embedding", embeddingThreads,
                embeddingQueueCapacity);
        this.elasticsearchSlots = new Semaphore(elasticsearchThreads, true);
        this.queryEmbeddingSlots = new Semaphore(embeddingThreads, true);
        this.elasticsearch = elasticsearchService;
        this.queryEmbedding = queryEmbeddingService;
    }

    private RagSearchExecutors(Executor elasticsearch, Executor queryEmbedding) {
        this.elasticsearch = elasticsearch;
        this.queryEmbedding = queryEmbedding;
        this.elasticsearchService = null;
        this.queryEmbeddingService = null;
        this.elasticsearchSlots = null;
        this.queryEmbeddingSlots = null;
    }

    static RagSearchExecutors directForTests() {
        return new RagSearchExecutors(Runnable::run, Runnable::run);
    }

    private static ExecutorService boundedPool(String prefix, int threads, int queueCapacity) {
        if (threads < 1 || threads > 32) throw new IllegalArgumentException(prefix + " threads must be 1 to 32");
        if (queueCapacity < 1 || queueCapacity > 10_000)
            throw new IllegalArgumentException(prefix + " queue capacity must be 1 to 10000");
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), namedFactory(prefix), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    CompletableFuture<Void> search(Runnable task) {
        return supply(elasticsearch, elasticsearchSlots, () -> { task.run(); return null; });
    }

    <T> CompletableFuture<T> search(java.util.function.Supplier<T> task) {
        return supply(elasticsearch, elasticsearchSlots, task);
    }

    <T> CompletableFuture<T> embed(java.util.function.Supplier<T> task) {
        return supply(queryEmbedding, queryEmbeddingSlots, task);
    }

    private <T> CompletableFuture<T> supply(Executor executor, Semaphore slots,
            java.util.function.Supplier<T> task) {
        java.util.Map<String, String> context = MDC.getCopyOfContextMap();
        java.util.function.Supplier<T> contextualTask = () -> {
            java.util.Map<String, String> previous = MDC.getCopyOfContextMap();
            if (context == null) MDC.clear(); else MDC.setContextMap(context);
            boolean acquired = false;
            try {
                if (slots != null) {
                    slots.acquire();
                    acquired = true;
                }
                return task.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CompletionException(interrupted);
            } finally {
                if (acquired) slots.release();
                if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
            }
        };
        CompletableFuture<T> result = new CompletableFuture<>();
        java.util.concurrent.FutureTask<Void> submitted = new java.util.concurrent.FutureTask<>(() -> {
            try {
                result.complete(contextualTask.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
            return null;
        });
        result.whenComplete((value, failure) -> {
            if (result.isCancelled()) submitted.cancel(true);
        });
        try {
            executor.execute(submitted);
            return result;
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            // Preserve recall and result semantics under saturation; execute on the bounded caller instead.
            try {
                result.complete(contextualTask.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
            return result;
        }
    }

    @PreDestroy
    public void shutdown() {
        if (elasticsearchService != null) elasticsearchService.shutdownNow();
        if (queryEmbeddingService != null) queryEmbeddingService.shutdownNow();
    }
}
