package com.example.raglab.application;

/** One file-level search candidate with separate summary and structured metadata descriptions. */
public record DocumentProfileHit(String documentId, String documentVersion, String fileName, String summary,
        String metadataDescription, String summaryStatus, String summaryCoverage, double score) {
    public DocumentProfileHit(String documentId, String fileName, String summary,
            String metadataDescription, double score) {
        this(documentId, null, fileName, summary, metadataDescription, null, null, score);
    }

    public DocumentProfileHit(String documentId, String fileName, String summary, double score) {
        this(documentId, null, fileName, summary, "", null, null, score);
    }

    public DocumentProfileHit {
        summary = summary == null ? "" : summary;
        metadataDescription = metadataDescription == null ? "" : metadataDescription;
        fileName = fileName == null ? "" : fileName;
    }
}
