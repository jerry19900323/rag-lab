package com.example.raglab.application;

/** Marks a completed chat invocation whose structured trace reports a technical execution failure. */
public class EvaluationExecutionException extends RuntimeException {
    private final String errorCode;
    public EvaluationExecutionException(String errorCode) {
        super("Chat execution reported a technical failure state");
        this.errorCode=errorCode==null?"CHAT_TECHNICAL_FAILURE":errorCode;
    }
    public String errorCode(){return errorCode;}
}
