package com.example.raglab.application;

public class KnowledgeBaseConflictException extends RuntimeException {
    public KnowledgeBaseConflictException() { super("A knowledge base with that name already exists"); }
}
