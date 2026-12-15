package com.example.raglab.application;

public class KnowledgeBaseNotFoundException extends RuntimeException {
    public KnowledgeBaseNotFoundException(String id) { super("Knowledge base not found: " + id); }
}
