package com.example.raglab.application;

/** Signals optimistic concurrency conflicts while editing an evaluation policy. */
public class EvaluationPolicyConflictException extends RuntimeException {
    public EvaluationPolicyConflictException(String message){super(message);}
}
