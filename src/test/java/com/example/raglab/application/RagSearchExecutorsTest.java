package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RagSearchExecutorsTest {
    @Test
    void cancellingSearchFutureInterruptsTheActualWorkerTask() throws Exception {
        RagSearchExecutors executors = new RagSearchExecutors(1, 1, 1, 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        try {
            var future = executors.search(() -> {
                started.countDown();
                try {
                    new CountDownLatch(1).await();
                    return "unreachable";
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CompletionException(exception);
                }
            });

            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(future.cancel(true)).isTrue();
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            executors.shutdown();
        }
    }
}
