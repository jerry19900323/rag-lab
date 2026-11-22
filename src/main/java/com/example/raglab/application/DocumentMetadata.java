package com.example.raglab.application;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 文档内容 Metadata；系统归属信息由索引模型单独提供。 */
public record DocumentMetadata(
        String title,
        String titleSource,
        String documentType,
        List<String> languages,
        List<String> topics,
        List<String> keywords,
        List<DocumentEntity> entities,
        List<String> documentSubjects,
        List<TimeReference> timeReferences,
        List<ApplicabilityDimension> applicabilityDimensions,
        List<String> applicabilityConditions,
        Map<String, Object> attributes,
        String coverageStatus) {

    /** 兼容已有直接构造调用。 */
    public DocumentMetadata(String title, List<String> topics, List<String> keywords,
            Map<String, Object> attributes, List<DocumentEntity> entities) {
        this(title, title == null ? null : "ORIGINAL", null, List.of(), topics, keywords, entities,
                List.of(), List.of(), List.of(), List.of(), attributes, "COMPLETE");
    }

    public DocumentMetadata(String title, List<String> topics, List<String> keywords,
            Map<String, Object> attributes) {
        this(title, topics, keywords, attributes, List.of());
    }

    public DocumentMetadata {
        titleSource = titleSource == null ? null : titleSource.toUpperCase(java.util.Locale.ROOT);
        documentType = documentType == null ? null : documentType.toUpperCase(java.util.Locale.ROOT);
        languages = immutableList(languages);
        topics = immutableList(topics);
        keywords = immutableList(keywords);
        entities = immutableList(entities);
        documentSubjects = immutableList(documentSubjects);
        timeReferences = immutableList(timeReferences);
        applicabilityDimensions = immutableList(applicabilityDimensions);
        applicabilityConditions = immutableList(applicabilityConditions);
        attributes = attributes == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        coverageStatus = coverageStatus == null ? "UNKNOWN" : coverageStatus;
    }

    private static <T> List<T> immutableList(List<T> values) {
        return values == null ? List.of() : List.copyOf(values);
    }

    public static DocumentMetadata empty() {
        return new DocumentMetadata(null, null, null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), Map.of(), "UNKNOWN");
    }

    public static DocumentMetadata fileNameTitle(String fileName) {
        if (fileName == null || fileName.isBlank()) return empty();
        DocumentMetadata empty = empty();
        return new DocumentMetadata(fileName.trim(), "FILE_NAME", "UNKNOWN", empty.languages(), empty.topics(),
                empty.keywords(), empty.entities(), empty.documentSubjects(), empty.timeReferences(),
                empty.applicabilityDimensions(), empty.applicabilityConditions(), empty.attributes(),
                "UNKNOWN");
    }

    /** 根据注册表返回允许精确过滤的内容字段；系统权限条件不从模型 Metadata 构造。 */
    public Map<String, Object> filterValues(MetadataFieldRegistry registry) {
        Map<String, Object> values = new LinkedHashMap<>();
        putIfFilterable(values, registry, "title", title);
        putIfFilterable(values, registry, "document_type", documentType);
        putIfFilterable(values, registry, "languages", languages);
        putIfFilterable(values, registry, "topics", topics);
        putIfFilterable(values, registry, "keywords", keywords);
        List<String> entityNames = entities.stream().flatMap(entity -> java.util.stream.Stream.concat(
                java.util.stream.Stream.of(entity.name()), entity.aliases().stream()))
                .filter(java.util.Objects::nonNull).map(String::trim).filter(value -> !value.isEmpty())
                .distinct().limit(100).toList();
        putIfFilterable(values, registry, "entity_names", entityNames);
        attributes.forEach((key, value) -> putIfFilterable(values, registry, key, value));
        return Map.copyOf(values);
    }

    private void putIfFilterable(Map<String, Object> target, MetadataFieldRegistry registry,
            String key, Object value) {
        if (value != null && (!(value instanceof List<?> list) || !list.isEmpty())
                && registry.isFilterable(key)) target.put(key, value);
    }

    /** 返回适合继承到各 Chunk 的精简文档级上下文。 */
    public Map<String, Object> inheritedValues(MetadataFieldRegistry registry) {
        Map<String, Object> values = new LinkedHashMap<>();
        put(values, "title", title);
        put(values, "titleSource", titleSource);
        put(values, "documentType", documentType);
        putList(values, "languages", languages.stream().limit(3).toList());
        putList(values, "topics", topics.stream().limit(5).toList());
        putList(values, "documentSubjects", documentSubjects.stream().limit(8).toList());
        if (!timeReferences.isEmpty()) values.put("timeReferences", timeReferences.stream().limit(20)
                .map(TimeReference::toMap).toList());
        if (!applicabilityDimensions.isEmpty()) values.put("applicabilityDimensions",
                applicabilityDimensions.stream().limit(12).map(ApplicabilityDimension::toMap).toList());
        putList(values, "applicabilityConditions", applicabilityConditions.stream().limit(10).toList());
        attributes.forEach((key, value) -> {
            if (registry.isFilterable(key)) values.put(key, value);
        });
        return Map.copyOf(values);
    }

    /** 返回当前 Chunk 可核实的局部 Metadata，并用有依据的短前缀补足向量检索上下文。 */
    public Map<String, Object> chunkValues(String content,
            List<com.example.raglab.domain.SourceReference> sourceReferences) {
        Map<String, Object> values = new LinkedHashMap<>();
        List<String> localTopics = topics.stream().filter(value -> contains(content, value)).limit(8).toList();
        List<String> localKeywords = keywords.stream().filter(value -> contains(content, value)).limit(15).toList();
        putList(values, "topics", localTopics);
        putList(values, "keywords", localKeywords);
        List<String> sections = sourceReferences.stream()
                .map(com.example.raglab.domain.SourceReference::sectionTitle)
                .filter(java.util.Objects::nonNull).map(String::trim).filter(value -> !value.isEmpty())
                .distinct().limit(5).toList();
        putList(values, "sectionPath", sections);
        List<Integer> pages = sourceReferences.stream()
                .map(com.example.raglab.domain.SourceReference::pageNumber)
                .filter(java.util.Objects::nonNull).distinct().sorted().toList();
        if (!pages.isEmpty()) {
            values.put("pageStart", pages.get(0));
            values.put("pageEnd", pages.get(pages.size() - 1));
        }
        List<Map<String, Object>> localEntities = entities.stream()
                .filter(entity -> contains(content, entity.name()))
                .filter(entity -> entity.evidence() == null || contains(content, entity.evidence()))
                .limit(30).map(DocumentMetadata::entityValues).toList();
        if (!localEntities.isEmpty()) values.put("chunkEntities", localEntities);
        Map<String, Object> localAttributes = new LinkedHashMap<>();
        attributes.forEach((key, value) -> {
            if (contains(content, value)) localAttributes.put(key, value);
            else if (value instanceof List<?> list) {
                List<?> matched = list.stream().filter(item -> contains(content, item)).limit(8).toList();
                if (!matched.isEmpty()) localAttributes.put(key, matched);
            }
        });
        if (!localAttributes.isEmpty()) values.put("attributes", localAttributes);
        String prefix = contextPrefix(sections);
        if (!prefix.isBlank()) values.put("contextPrefix", prefix);
        return Map.copyOf(values);
    }

    /** Context is intentionally limited to document identity and the current source section. */
    public String contextPrefix(List<String> sections) {
        List<String> parts = new ArrayList<>();
        if (title != null && !title.isBlank()) parts.add("文档标题：" + title);
        if (!documentSubjects.isEmpty()) parts.add("文档主体：" + String.join("、", documentSubjects.stream()
                .limit(5).toList()));
        if (sections != null && !sections.isEmpty()) parts.add("章节：" + String.join(" / ", sections));
        String prefix = String.join("；", parts);
        return prefix.length() > 500 ? prefix.substring(0, 500) : prefix;
    }

    private static Map<String, Object> entityValues(DocumentEntity entity) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", entity.name());
        put(fields, "type", entity.type());
        put(fields, "role", entity.role());
        putList(fields, "aliases", entity.aliases());
        put(fields, "evidence", entity.evidence());
        return Map.copyOf(fields);
    }

    private static void put(Map<String, Object> values, String key, Object value) {
        if (value != null) values.put(key, value);
    }

    private static void putList(Map<String, Object> values, String key, List<?> value) {
        if (value != null && !value.isEmpty()) values.put(key, value);
    }

    private boolean contains(String content, Object value) {
        return value instanceof String text && content.toLowerCase(java.util.Locale.ROOT)
                .contains(text.toLowerCase(java.util.Locale.ROOT));
    }

    public boolean isEmpty() {
        return title == null && documentType == null && languages.isEmpty() && topics.isEmpty()
                && keywords.isEmpty() && attributes.isEmpty() && entities.isEmpty() && documentSubjects.isEmpty()
                && timeReferences.isEmpty() && applicabilityDimensions.isEmpty()
                && applicabilityConditions.isEmpty();
    }

    /** 序列化业务 Metadata，不包含系统标识或权限信息。 */
    public Map<String, Object> toMap() {
        Map<String, Object> values = new LinkedHashMap<>();
        put(values, "title", title);
        put(values, "title_source", titleSource);
        put(values, "document_type", documentType);
        putList(values, "languages", languages);
        putList(values, "topics", topics);
        putList(values, "keywords", keywords);
        if (!entities.isEmpty()) values.put("entities", entities.stream()
                .map(DocumentMetadata::entityValues).toList());
        putList(values, "document_subject", documentSubjects);
        if (!timeReferences.isEmpty()) values.put("time_references", timeReferences.stream()
                .map(TimeReference::toMap).toList());
        if (!applicabilityDimensions.isEmpty() || !applicabilityConditions.isEmpty()) {
            Map<String, Object> applicability = new LinkedHashMap<>();
            if (!applicabilityDimensions.isEmpty()) applicability.put("dimensions",
                    applicabilityDimensions.stream().map(ApplicabilityDimension::toMap).toList());
            putList(applicability, "conditions", applicabilityConditions);
            values.put("applicability", applicability);
        }
        if (!attributes.isEmpty()) values.put("attributes", attributes);
        if (!"UNKNOWN".equals(coverageStatus)) values.put("coverage_status", coverageStatus);
        return Map.copyOf(values);
    }

    /** 摘要召回说明中加入结构化信息，但不作为最终回答证据。 */
    public String retrievalDescription() {
        StringBuilder description = new StringBuilder();
        append(description, title == null ? null : "Title: " + title);
        append(description, documentType == null ? null : "Type: " + documentType);
        languages.forEach(value -> append(description, "Language: " + value));
        topics.forEach(value -> append(description, "Topic: " + value));
        keywords.forEach(value -> append(description, "Keyword: " + value));
        documentSubjects.forEach(value -> append(description, "Subject: " + value));
        entities.forEach(entity -> append(description, "Entity: " + entity.name()
                + (entity.role() == null ? "" : " (" + entity.role() + ")")));
        timeReferences.forEach(value -> append(description, "Time: " + value.rawText()));
        applicabilityConditions.forEach(value -> append(description, "Applies when: " + value));
        applicabilityDimensions.forEach(value -> append(description, "Applies to " + value.dimension()
                + ": " + String.join(", ", value.values())));
        attributes.forEach((key, value) -> append(description, key + ": " + value));
        return description.toString().trim();
    }

    private void append(StringBuilder target, String value) {
        if (value == null || value.isBlank() || target.length() >= 2_500) return;
        if (!target.isEmpty()) target.append("; ");
        target.append(value, 0, Math.min(value.length(), 2_500 - target.length()));
    }

    public record TimeReference(String type, String rawText, String normalizedStart,
            String normalizedEnd, String precision) {
        public Map<String, Object> toMap() {
            Map<String, Object> value = new LinkedHashMap<>();
            put(value, "type", type);
            put(value, "raw_text", rawText);
            put(value, "normalized_start", normalizedStart);
            put(value, "normalized_end", normalizedEnd);
            put(value, "precision", precision);
            return Map.copyOf(value);
        }
    }

    public record ApplicabilityDimension(String dimension, List<String> values) {
        public ApplicabilityDimension {
            values = immutableList(values);
        }

        public Map<String, Object> toMap() {
            return Map.of("dimension", dimension, "values", values);
        }
    }
}
