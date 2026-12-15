package com.example.raglab.application;

public class DocumentIndexJobNotFoundException extends RuntimeException {
    public DocumentIndexJobNotFoundException() { super("Document indexing job not found"); }
}
