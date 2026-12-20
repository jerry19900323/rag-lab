package com.example.raglab.application;

import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounds concurrent model calls made only by evaluation scorers. */
@Component
public final class EvaluationModelCallLimiter {
    private final Semaphore permits;

    public EvaluationModelCallLimiter(@Value("${rag.evaluation.scoring.max-concurrent-model-calls:2}") int maximum) {
        if(maximum<1)throw new IllegalArgumentException("max-concurrent-model-calls must be positive");
        permits=new Semaphore(maximum,true);
    }

    public boolean tryAcquire(){return permits.tryAcquire();}
    public void release(){permits.release();}
    public int availablePermits(){return permits.availablePermits();}
}
