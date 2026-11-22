package com.example.raglab.application;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 控制哪些业务 Metadata 字段允许用于精确过滤。 */
@Component
public class MetadataFieldRegistry {
    private static final Pattern FIELD_NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private final Set<String> filterableFields;

    /** 根据配置创建字段注册表；字段名以逗号分隔。 */
    public MetadataFieldRegistry(@Value("${rag.metadata.filterable-fields:title,topics,keywords,entity_names}") String fields) {
        Set<String> parsed = new LinkedHashSet<>();
        Arrays.stream(fields.split(",")).map(String::trim).filter(field -> !field.isEmpty())
                .filter(FIELD_NAME.asPredicate()).forEach(parsed::add);
        this.filterableFields = Set.copyOf(parsed);
    }

    /** 创建仅含通用默认字段的注册表，供无 Spring 容器的调用方使用。 */
    public static MetadataFieldRegistry defaults() {
        return new MetadataFieldRegistry("title,topics,keywords,entity_names");
    }

    /** 判断字段是否允许进入过滤条件。 */
    public boolean isFilterable(String field) {
        return field != null && filterableFields.contains(field);
    }

    /** 移除未注册字段和非法值；系统标识不得通过此方法构造业务过滤条件。 */
    public Map<String, String> validateFilters(Map<String, String> filters) {
        if (filters == null || filters.isEmpty()) return Map.of();
        Map<String, String> valid = new java.util.LinkedHashMap<>();
        filters.forEach((field, value) -> {
            if (isFilterable(field) && value != null && !value.isBlank() && value.length() <= 512)
                valid.put(field, value.trim());
        });
        return Map.copyOf(valid);
    }

    /** 返回当前已注册的过滤字段集合。 */
    public Set<String> filterableFields() {
        return filterableFields;
    }
}
