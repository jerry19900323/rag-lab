package com.example.raglab.application;

/** Result of regenerating a summary without rebuilding document Chunk embeddings. */
public record DocumentSummaryRefreshResult(String documentId, String documentVersion,
        String summary, String status, String coverage, int processedWindows, int totalWindows) {}
