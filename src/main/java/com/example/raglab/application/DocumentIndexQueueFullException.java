package com.example.raglab.application;

public class DocumentIndexQueueFullException extends RuntimeException {
    public DocumentIndexQueueFullException() { super("Document indexing queue is full; retry later"); }
}
