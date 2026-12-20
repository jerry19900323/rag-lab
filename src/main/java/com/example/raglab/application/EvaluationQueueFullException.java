package com.example.raglab.application;

/** Indicates that bounded evaluation execution capacity is exhausted. */
public class EvaluationQueueFullException extends RuntimeException {
    public EvaluationQueueFullException(String message) { super(message); }
}
