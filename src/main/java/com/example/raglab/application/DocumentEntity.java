package com.example.raglab.application;

import java.util.List;

/** 文档中经原文证据验证的实体及其关系。 */
public record DocumentEntity(String name, String type, String role, List<String> aliases,
        String evidence, int chunkIndex) {

    public DocumentEntity(String name, String type, String role, String evidence, int chunkIndex) {
        this(name, type, role, List.of(), evidence, chunkIndex);
    }

    public DocumentEntity {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
    }
}
