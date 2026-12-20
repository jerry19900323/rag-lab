package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class EvaluationModelCallLimiterTest {
    @Test void enforcesBoundedEvaluationOnlyModelConcurrencyAndReleasesPermits(){
        EvaluationModelCallLimiter limiter=new EvaluationModelCallLimiter(2);
        assertTrue(limiter.tryAcquire());assertTrue(limiter.tryAcquire());assertFalse(limiter.tryAcquire());
        limiter.release();assertTrue(limiter.tryAcquire());
        limiter.release();limiter.release();assertEquals(2,limiter.availablePermits());
    }

    @Test void rejectsInvalidCapacity(){assertThrows(IllegalArgumentException.class,()->new EvaluationModelCallLimiter(0));}
}
