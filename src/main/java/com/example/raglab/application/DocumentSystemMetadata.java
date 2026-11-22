package com.example.raglab.application;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 由入库流程和可信来源提供的系统 Metadata，不参与模型提取。 */
public record DocumentSystemMetadata(String documentId, String documentVersion, String sourceType,
        String sourceRef, String fileName, String mimeType, Instant ingestedAt, String contentHash) {

    public Map<String, Object> toMap() {
        Map<String, Object> values = new LinkedHashMap<>();
        put(values, "document_id", documentId);
        put(values, "document_version", documentVersion);
        put(values, "source_type", sourceType);
        put(values, "source_ref", sourceRef);
        put(values, "file_name", fileName);
        put(values, "mime_type", mimeType);
        put(values, "ingested_at", ingestedAt == null ? null : ingestedAt.toString());
        put(values, "content_hash", contentHash);
        return Map.copyOf(values);
    }

    private void put(Map<String, Object> target, String key, Object value) {
        if (value != null) target.put(key, value);
    }
}
