package com.example.raglab.api;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.slf4j.MDC;

/** 为可能阻塞于模型、Redis 和 ES I/O 的 SSE 请求提供有界执行器。 */
@Component
public class ChatRequestExecutor implements Executor {
    private final ExecutorService delegate;

    public ChatRequestExecutor(
            @Value("${rag.chat.request-threads:8}") int threads,
            @Value("${rag.chat.request-queue-capacity:64}") int queueCapacity) {
        if (threads < 1 || threads > 64) throw new IllegalArgumentException("chat request threads must be 1 to 64");
        if (queueCapacity < 1 || queueCapacity > 10_000)
            throw new IllegalArgumentException("chat request queue capacity must be 1 to 10000");
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "rag-chat-request-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.delegate = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void execute(Runnable command) {
        java.util.Map<String, String> context = MDC.getCopyOfContextMap();
        delegate.execute(() -> {
            java.util.Map<String, String> previous = MDC.getCopyOfContextMap();
            if (context == null) MDC.clear(); else MDC.setContextMap(context);
            try {
                command.run();
            } finally {
                if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
            }
        });
    }

    @PreDestroy
    public void shutdown() {
        delegate.shutdownNow();
    }
}
