package com.example.raglab.application;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/** 提取有原文依据的可选文档 Metadata；提取失败不阻断入库。 */
@Service
public class DocumentMetadataExtractor {
    private static final Logger logger = LoggerFactory.getLogger(DocumentMetadataExtractor.class);
    private static final int MAX_FIELDS = 40;
    private static final int MAX_ATTRIBUTE_CHARACTERS = 8_000;
    private static final int EXTRACTION_WINDOW_CHARACTERS = 12_000;
    private static final java.util.Set<String> DOCUMENT_TYPES = java.util.Set.of(
            "RESUME", "POLICY", "CONTRACT", "TECHNICAL_DOCUMENT", "PRODUCT_MANUAL",
            "MEETING_MINUTES", "ARTICLE", "OTHER", "UNKNOWN");
    private static final java.util.Set<String> ENTITY_TYPES = java.util.Set.of(
            "PERSON", "ORGANIZATION", "PRODUCT", "SYSTEM", "PROJECT", "LOCATION", "DOCUMENT", "OTHER");
    private static final java.util.Set<String> TIME_TYPES = java.util.Set.of(
            "PUBLISHED_AT", "EFFECTIVE_FROM", "EFFECTIVE_UNTIL", "COVERAGE_PERIOD", "EVENT_DATE", "OTHER");
    private static final java.util.Set<String> APPLICABILITY_DIMENSIONS = java.util.Set.of(
            "ORGANIZATION", "DEPARTMENT", "ROLE", "REGION", "PRODUCT", "PRODUCT_VERSION", "OTHER");
    private final ModelSelectionResolver models;
    private final ChatCompletionClient completion;
    private final boolean deduplicateInputOverlap;

    public DocumentMetadataExtractor(ModelSelectionResolver models, ChatCompletionClient completion) {
        this(models, completion, false);
    }

    @Autowired
    public DocumentMetadataExtractor(ModelSelectionResolver models, ChatCompletionClient completion,
            @Value("${rag.metadata.input.deduplicate-overlap:false}") boolean deduplicateInputOverlap) {
        this.models = models;
        this.completion = completion;
        this.deduplicateInputOverlap = deduplicateInputOverlap;
    }

    /** 优先使用专用信息提取模型；未配置时回退到摘要、回答或聊天模型，并逐项核对原文。 */
    public DocumentMetadata extract(DocumentProcessingResult document) {
        long resolutionStarted = System.nanoTime();
        ResolvedModel model;
        try {
            model = resolveModel(document.fileName());
        } catch (RuntimeException exception) {
            logger.warn("Document metadata model resolution failed: analysisId={}, task=METADATA, "
                            + "failureStage=MODEL_RESOLUTION, reasonCode={}", MDC.get("analysisId"),
                    exception.getClass().getSimpleName());
            return fileNameFallback(document.fileName(), "PARTIAL");
        }
        logger.info("Document metadata model resolution completed: analysisId={}, task=METADATA, "
                        + "selectedPurpose={}, fallbackUsed={}, provider={}, modelId={}, resolutionMs={}",
                MDC.get("analysisId"), model == null ? null : model.usageType(),
                model != null && model.usageType() != ModelPurpose.INFORMATION_EXTRACTION,
                model == null ? null : model.provider(), model == null ? null : model.modelId(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - resolutionStarted));
        if (model == null) return fileNameFallback(document.fileName(), "PARTIAL");
        try {
            long windowsPreparationStarted = System.nanoTime();
            String content = document.chunks().stream().map(chunk -> chunk.content())
                    .collect(java.util.stream.Collectors.joining("\n"));
            List<Map<String, Object>> extracted = new ArrayList<>();
            MetadataSampleSet sampleSet = buildMetadataSamples(document, deduplicateInputOverlap);
            List<String> windows = sampleSet.windows();
            logger.info("Metadata windows prepared: analysisId={}, task=METADATA, windowCount={}, "
                            + "sourceCharacters={}, chunkJoinedCharacters={}, legacySampleCharacters={}, "
                            + "sampleCharacters={}, overlapCharactersRemoved={}, overlapDeduplicationEnabled={}, "
                            + "overlapDeduplicationApplied={}, overlapDeduplicationRatio={}, fallbackReason={}, "
                            + "windowLengths={}, chunkCount={}, firstChunkIndex={}, lastChunkIndex={}, "
                            + "windowPreparationMs={}",
                    MDC.get("analysisId"), windows.size(), document.characterCount(),
                    content.length(), sampleSet.legacySampleCharacters(), sampleSet.sampleCharacters(),
                    sampleSet.overlapCharactersRemoved(), deduplicateInputOverlap,
                    sampleSet.overlapDeduplicationApplied(), sampleSet.overlapDeduplicationRatio(),
                    sampleSet.fallbackReason(), windows.stream().map(String::length).toList(), document.chunks().size(),
                    document.chunks().isEmpty() ? -1 : document.chunks().get(0).index(),
                    document.chunks().isEmpty() ? -1
                            : document.chunks().get(document.chunks().size() - 1).index(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                            System.nanoTime() - windowsPreparationStarted));
            int failedWindows = 0;
            for (int index = 0; index < windows.size(); index++) {
                try {
                    Map<String, Object> response = extractWindow(model, windows.get(index), index, windows.size());
                    if (Boolean.TRUE.equals(response.get("__extraction_failed"))) {
                        failedWindows++;
                        logger.warn("Document metadata window response rejected: analysisId={}, task=METADATA, "
                                        + "windowIndex={}, windowCount={}, failureStage={}", MDC.get("analysisId"), index,
                                windows.size(), response.getOrDefault("__failure_stage", "UNKNOWN"));
                    } else {
                        if (Boolean.TRUE.equals(response.get("__coverage_partial"))) failedWindows++;
                        logMappedFieldCandidates(response, index, windows.size());
                        extracted.add(response);
                    }
                } catch (RuntimeException exception) {
                    failedWindows++;
                    logger.warn("Document metadata extraction window failed: analysisId={}, task=METADATA, "
                                    + "windowIndex={}, windowCount={}, reasonCode={}",
                            MDC.get("analysisId"), index, windows.size(), safeReason(exception));
                }
            }
            long mergeStarted = System.nanoTime();
            Map<String, Object> merged = merge(extracted);
            logger.info("Metadata merge completed: analysisId={}, task=METADATA, windows={}, "
                            + "entityCandidates={}, topicCandidates={}, keywordCandidates={}, subjectCandidates={}, "
                            + "mergeMs={}", MDC.get("analysisId"), extracted.size(),
                    valueCount(merged.get("entities")), valueCount(merged.get("topics")),
                    valueCount(merged.get("keywords")), valueCount(merged.get("document_subject")),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mergeStarted));
            long validationStarted = System.nanoTime();
            DocumentMetadata metadata = validate(merged, content, document,
                    failedWindows == 0 ? "COMPLETE" : "PARTIAL");
            long validationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - validationStarted);
            if ("FILE_NAME".equals(metadata.titleSource()) && !hasSubstantiveMetadata(metadata)) {
                metadata = withCoverage(metadata, "PARTIAL");
            }
            logger.info("Document metadata validation completed: analysisId={}, task=METADATA, rawFieldCount={}, "
                            + "rawEntityCount={}, acceptedEntityCount={}, rawTopicCount={}, acceptedTopicCount={}, "
                            + "rawKeywordCount={}, acceptedKeywordCount={}, rawSubjectCount={}, acceptedSubjectCount={}, "
                            + "rawTimeReferenceCount={}, acceptedTimeReferenceCount={}, rawAttributeCount={}, "
                            + "acceptedAttributeCount={}, validatedTitlePresent={}, validatedType={}, coverageStatus={}",
                    MDC.get("analysisId"), merged.size(), valueCount(merged.get("entities")),
                    metadata.entities().size(), valueCount(merged.get("topics")), metadata.topics().size(),
                    valueCount(merged.get("keywords")), metadata.keywords().size(),
                    valueCount(merged.get("document_subject")), metadata.documentSubjects().size(),
                    valueCount(merged.get("time_references")), metadata.timeReferences().size(),
                    valueCount(merged.get("attributes")), metadata.attributes().size(),
                    metadata.title() != null && !metadata.title().isBlank(), metadata.documentType(),
                    metadata.coverageStatus());
            logger.info("Metadata validation duration: analysisId={}, task=METADATA, validationMs={}, "
                            + "coverageStatus={}", MDC.get("analysisId"), validationMs, metadata.coverageStatus());
            logger.info("Document metadata task completed: analysisId={}, task=METADATA, chunkCount={}, windowCount={}, "
                            + "failedWindowCount={}, coverageStatus={}, entityCount={}, topicCount={}, keywordCount={}, attributeCount={}",
                    MDC.get("analysisId"), document.chunks().size(), windows.size(), failedWindows,
                    metadata.coverageStatus(),
                    metadata.entities().size(), metadata.topics().size(), metadata.keywords().size(),
                    metadata.attributes().size());
            return metadata;
        } catch (RuntimeException exception) {
            logger.warn("Document metadata extraction was skipped: analysisId={}, task=METADATA, "
                            + "chunkCount={}, failureStage=EXTRACTOR, reasonCode={}", MDC.get("analysisId"),
                    document.chunks().size(), safeReason(exception));
            return fileNameFallback(document.fileName(), "PARTIAL");
        }
    }

    private DocumentMetadata fileNameFallback(String fileName, String coverageStatus) {
        DocumentMetadata fallback = DocumentMetadata.fileNameTitle(fileName);
        return new DocumentMetadata(fallback.title(), fallback.titleSource(), fallback.documentType(),
                fallback.languages(), fallback.topics(), fallback.keywords(), fallback.entities(),
                fallback.documentSubjects(), fallback.timeReferences(), fallback.applicabilityDimensions(),
                fallback.applicabilityConditions(), fallback.attributes(), coverageStatus);
    }

    private int valueCount(Object value) {
        if (value instanceof List<?> list) return list.size();
        if (value instanceof Map<?, ?> map) return map.size();
        return value == null ? 0 : 1;
    }

    private String valueType(Object value) {
        if (value == null) return "NULL_OR_MISSING";
        if (value instanceof List<?>) return "ARRAY";
        if (value instanceof Map<?, ?>) return "OBJECT";
        if (value instanceof String) return "STRING";
        if (value instanceof Number) return "NUMBER";
        if (value instanceof Boolean) return "BOOLEAN";
        return "OTHER";
    }

    private void logMappedFieldCandidates(Map<String, Object> response, int window, int windowCount) {
        for (String field : List.of("entities", "topics", "keywords", "document_subject",
                "time_references", "applicability", "attributes")) {
            Object value = response.get(field);
            logger.info("Metadata mapped candidates observed: analysisId={}, task=METADATA, window={}/{}, "
                            + "fieldPath={}, inputType={}, mappedCandidateCount={}",
                    MDC.get("analysisId"), window + 1, windowCount, field,
                    response.containsKey(field) ? valueType(value) : "MISSING", valueCount(value));
        }
        Object rawSubjects = response.get("document_subject");
        Object rawEntities = response.get("entities");
        logger.info("[METADATA-DIAGNOSTIC] Subject and entity candidate shapes: analysisId={}, window={}/{}, "
                        + "subjectType={}, subjectCandidateCount={}, entityType={}, entityCandidateCount={}",
                MDC.get("analysisId"), window + 1, windowCount,
                response.containsKey("document_subject") ? valueType(rawSubjects) : "MISSING",
                valueCount(rawSubjects), response.containsKey("entities") ? valueType(rawEntities) : "MISSING",
                valueCount(rawEntities));
    }

    private Map<String, Object> extractWindow(ResolvedModel model, String sample, int windowIndex, int windowCount) {
        String previousIndex = MDC.get("metadataWindowIndex");
        String previousCount = MDC.get("metadataWindowCount");
        MDC.put("metadataWindowIndex", Integer.toString(windowIndex));
        MDC.put("metadataWindowCount", Integer.toString(windowCount));
        try {
            return completion.extractDocumentMetadata(model, sample);
        } finally {
            restoreMdc("metadataWindowIndex", previousIndex);
            restoreMdc("metadataWindowCount", previousCount);
        }
    }

    private void restoreMdc(String key, String value) {
        if (value == null) MDC.remove(key);
        else MDC.put(key, value);
    }

    private ResolvedModel resolveModel(String fileName) {
        List<ModelPurpose> purposes = List.of(ModelPurpose.INFORMATION_EXTRACTION,
                ModelPurpose.DOCUMENT_SUMMARY, ModelPurpose.ANSWER, ModelPurpose.CHAT);
        for (int index = 0; index < purposes.size(); index++) {
            ModelPurpose purpose = purposes.get(index);
            Optional<ResolvedModel> resolved = models.resolve(purpose);
            if (resolved.isPresent()) {
                ResolvedModel model = resolved.get();
                logger.info("Document metadata model selected: analysisId={}, task=METADATA, requestedPurpose={}, "
                                + "selectedPurpose={}, fallbackUsed={}, provider={}, modelId={}",
                        MDC.get("analysisId"), ModelPurpose.INFORMATION_EXTRACTION, model.usageType(), index > 0,
                        model.provider(), model.modelId());
                return model;
            }
            logger.info("Document metadata model purpose unavailable: analysisId={}, task=METADATA, "
                            + "purpose={}, fallbackAvailable={}", MDC.get("analysisId"), purpose,
                    index + 1 < purposes.size());
        }
        logger.warn("No enabled model assignment resolved for document metadata extraction: analysisId={}, "
                        + "task=METADATA, checkedPurposes={}", MDC.get("analysisId"), purposes);
        return null;
    }

    private DocumentMetadata validate(Map<String, Object> raw, String sourceText,
            DocumentProcessingResult document, String coverageStatus) {
        if (raw == null) return DocumentMetadata.empty();
        String proposedTitle = boundedString(raw.get("title"), 300);
        String proposedTitleSource = enumValue(raw.get("title_source"),
                java.util.Set.of("ORIGINAL", "GENERATED", "FILE_NAME"), null);
        String title = null;
        String titleSource = null;
        if (proposedTitle != null && "ORIGINAL".equals(proposedTitleSource)
                && containsIgnoreCase(sourceText, proposedTitle)) {
            title = proposedTitle;
            titleSource = "ORIGINAL";
        } else if (proposedTitle != null && "GENERATED".equals(proposedTitleSource)) {
            title = proposedTitle;
            titleSource = "GENERATED";
        } else if (document.fileName() != null && !document.fileName().isBlank()) {
            title = document.fileName().trim();
            titleSource = "FILE_NAME";
        }
        String documentType = enumValue(raw.get("document_type"), DOCUMENT_TYPES, "UNKNOWN");
        List<String> languages = languages(raw.get("languages"));
        List<String> topics = verifiedConceptList("topics", raw.get("topics"), sourceText, 5);
        List<String> keywords = verifiedConceptList("keywords", raw.get("keywords"), sourceText, 15);
        Map<String, Object> attributes = new LinkedHashMap<>();
        Object rawAttributes = raw.get("attributes");
        if (rawAttributes instanceof Map<?, ?> map) {
            int accepted = 0;
            int attributeCharacters = 0;
            int structureInvalid = 0;
            int evidenceRejected = 0;
            int overBudget = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (accepted >= MAX_FIELDS || attributeCharacters >= MAX_ATTRIBUTE_CHARACTERS) {
                    overBudget++;
                    continue;
                }
                if (!(entry.getKey() instanceof String key) || !key.matches("[a-z][a-z0-9_]{0,63}")
                        || SetOfReserved.contains(key)) {
                    structureInvalid++;
                    continue;
                }
                Object value = entry.getValue();
                String verified = verifiedString(value, sourceText,
                        Math.min(512, MAX_ATTRIBUTE_CHARACTERS - attributeCharacters));
                if (verified != null) {
                    attributes.put(key, verified);
                    attributeCharacters += verified.length();
                    accepted++;
                } else {
                    List<String> values = verifiedList(value, sourceText, 10);
                    int length = values.stream().mapToInt(String::length).sum();
                    if (!values.isEmpty() && attributeCharacters + length <= MAX_ATTRIBUTE_CHARACTERS) {
                        attributes.put(key, values);
                        attributeCharacters += length;
                        accepted++;
                    } else if (values.isEmpty()) evidenceRejected++;
                    else overBudget++;
                }
            }
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=attributes, "
                            + "stage=STRUCTURE_EVIDENCE_AND_BUDGET, inputType=OBJECT, candidateCount={}, "
                            + "structureInvalidCount={}, evidenceRejectedCount={}, duplicateCount=0, "
                            + "overBudgetCount={}, acceptedCount={}", MDC.get("analysisId"), map.size(),
                    structureInvalid, evidenceRejected, overBudget, accepted);
        } else {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=attributes, "
                            + "stage=STRUCTURE_EVIDENCE_AND_BUDGET, inputType={}, candidateCount={}, "
                            + "structureInvalidCount={}, evidenceRejectedCount=0, duplicateCount=0, "
                            + "overBudgetCount=0, acceptedCount=0", MDC.get("analysisId"), valueType(rawAttributes),
                    valueCount(rawAttributes), rawAttributes == null ? 0 : valueCount(rawAttributes));
        }
        List<String> subjectReferencesForDiagnostics = subjectReferencesForDiagnostics(raw.get("document_subject"));
        List<DocumentEntity> entities = verifiedEntities(raw.get("entities"), sourceText, document,
                subjectReferencesForDiagnostics);
        Object normalizedSubjects = normalizeSubjects(raw.get("document_subject"));
        List<String> subjects = verifiedSubjects(normalizedSubjects, entities);
        List<DocumentMetadata.TimeReference> timeReferences = timeReferences(raw.get("time_references"), sourceText);
        Map<?, ?> applicability = normalizeApplicability(raw.get("applicability"));
        List<DocumentMetadata.ApplicabilityDimension> dimensions = applicabilityDimensions(
                applicability.get("dimensions"), sourceText);
        List<String> conditions = verifiedList(applicability.get("conditions"), sourceText, 20, 500);
        return new DocumentMetadata(title, titleSource, documentType, languages, topics, keywords, entities,
                subjects, timeReferences, dimensions, conditions, attributes, coverageStatus);
    }

    private List<DocumentEntity> verifiedEntities(Object value, String sourceText,
            DocumentProcessingResult document, List<String> subjectReferencesForDiagnostics) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=entities, "
                            + "inputType={}, candidateCount={}, structureInvalidCount={}, evidenceRejectedCount=0, "
                            + "duplicateCount=0, overBudgetCount=0, acceptedCount=0",
                    MDC.get("analysisId"), valueType(value), valueCount(value), valueCount(value));
            return List.of();
        }
        List<DocumentEntity> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        int structureInvalid = 0;
        int evidenceRejected = 0;
        int duplicates = 0;
        int overBudget = 0;
        int subjectLinkedCandidateCount = 0;
        int subjectLinkedAcceptedCount = 0;
        int subjectLinkedEvidenceRejectedCount = 0;
        int subjectLinkedChunkRejectedCount = 0;
        int subjectLinkedDuplicateCount = 0;
        int subjectLinkedOverBudgetCount = 0;
        ReconstructedSource reconstructedSource = reconstructSource(document);
        int index = 0;
        for (Object item : list) {
            if (result.size() >= 100) {
                overBudget += list.size() - index;
                subjectLinkedOverBudgetCount += countSubjectLinkedEntities(
                        list, index, subjectReferencesForDiagnostics);
                break;
            }
            index++;
            int candidateIndex = index - 1;
            if (!(item instanceof Map<?, ?> entity)) {
                structureInvalid++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate rejected: analysisId={}, "
                                + "candidateIndex={}, rawCandidateType={}, accepted=false, reasonCode=NOT_OBJECT",
                        MDC.get("analysisId"), candidateIndex,
                        item == null ? "NULL" : item.getClass().getSimpleName());
                continue;
            }
            Object rawName = entity.get("name");
            if (!(rawName instanceof String)) {
                structureInvalid++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate rejected: analysisId={}, "
                                + "candidateIndex={}, nameInputType={}, typeInputType={}, accepted=false, "
                                + "reasonCode=NAME_NOT_STRING", MDC.get("analysisId"), candidateIndex,
                        valueType(rawName), valueType(entity.get("type")));
                continue;
            }
            String rawEntityName = (String) rawName;
            boolean subjectLinked = isSubjectReference(rawEntityName, subjectReferencesForDiagnostics);
            if (subjectLinked) subjectLinkedCandidateCount++;
            String name = verifiedString(entity.get("name"), sourceText, 180);
            // 实体名称用于定位原文；其余描述字段均为可选，只在原文可核实时保留。
            String type = enumValue(entity.get("type"), ENTITY_TYPES, null);
            String role = verifiedString(entity.get("role"), sourceText, 300);
            String proposedRole = role;
            String evidence = verifiedString(entity.get("evidence"), sourceText, 1000);
            List<String> aliases = verifiedList(entity.get("aliases"), sourceText, 10);
            if (name == null) {
                evidenceRejected++;
                if (subjectLinked) subjectLinkedEvidenceRejectedCount++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate rejected: analysisId={}, "
                                + "candidateIndex={}, type={}, accepted=false, "
                                + "sourceContainsName={}, nameLength={}, reasonCode={}",
                        MDC.get("analysisId"), candidateIndex, entity.get("type"),
                        containsIgnoreCase(sourceText, rawEntityName.trim()), rawEntityName.trim().length(),
                        entityNameRejectionReason(rawEntityName, sourceText));
                continue;
            }
            if (evidence != null && !containsIgnoreCase(evidence, name)) evidence = null;
            List<com.example.raglab.domain.DocumentChunk> nameChunks = document.chunks().stream()
                    .filter(chunk -> containsIgnoreCase(chunk.content(), name)).toList();
            int chunkIndex = nameChunks.stream()
                    .mapToInt(com.example.raglab.domain.DocumentChunk::index).findFirst().orElse(-1);
            if (chunkIndex < 0) {
                evidenceRejected++;
                if (subjectLinked) subjectLinkedChunkRejectedCount++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate rejected: analysisId={}, "
                                + "candidateIndex={}, type={}, accepted=false, sourceContainsName=true, "
                                + "nameMatchingChunkCount=0, reasonCode=NO_CHUNK_CONTAINS_NAME",
                        MDC.get("analysisId"), candidateIndex, type);
                continue;
            }
            List<Integer> nameMatchingChunkIndices = nameChunks.stream()
                    .map(com.example.raglab.domain.DocumentChunk::index).toList();
            int nameChunkIndex = chunkIndex;
            RoleAttribution roleAttribution = proposedRole == null
                    ? RoleAttribution.notVerified("ROLE_NOT_VERIFIED_IN_SOURCE")
                    : verifyRoleAttribution(name, proposedRole, reconstructedSource, document, list);
            boolean roleRetained = roleAttribution.verified();
            String roleReasonCode = roleAttribution.reasonCode();
            List<Integer> roleEvidenceChunkIndices = roleAttribution.chunkIndices();
            if (roleRetained) {
                role = proposedRole;
                evidence = roleAttribution.evidence();
                if (!roleEvidenceChunkIndices.isEmpty()) chunkIndex = roleEvidenceChunkIndices.get(0);
            } else {
                role = null;
                // 未能证明角色归属时，不把模型提供的“姓名+角色”描述当作可追溯事实保存。
                if (proposedRole != null && evidence != null && containsIgnoreCase(evidence, proposedRole))
                    evidence = null;
            }
            // 未通过原文关系校验的角色不进入输出；原始主张仅用于区分同名候选，防止误合并。
            int identityChunkIndex = roleRetained ? chunkIndex : nameChunkIndex;
            String identity = name.toLowerCase(Locale.ROOT) + "|"
                    + (roleRetained ? role.toLowerCase(Locale.ROOT)
                            : "UNVERIFIED:" + (proposedRole == null ? ""
                                    : proposedRole.toLowerCase(Locale.ROOT))
                                    + "|type:" + (type == null ? "" : type) + "|chunk:" + identityChunkIndex);
            String selectedEvidence = evidence;
            if (selectedEvidence != null && (roleRetained
                    ? reconstructedSource == null || !containsIgnoreCase(reconstructedSource.text(), selectedEvidence)
                    : document.chunks().stream().filter(chunk -> chunk.index() == nameChunkIndex)
                            .noneMatch(chunk -> containsIgnoreCase(chunk.content(), selectedEvidence))))
                evidence = null;
            if (seen.add(identity)) {
                result.add(new DocumentEntity(name, type, role, aliases, evidence, chunkIndex));
                if (subjectLinked) subjectLinkedAcceptedCount++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate accepted: analysisId={}, "
                                + "candidateIndex={}, type={}, roleRetained={}, roleReasonCode={}, "
                                + "nameMatchingChunkIndices={}, roleEvidenceChunkIndices={}, "
                                + "roleTextChunkIndices={}, roleEvidenceMatchCount={}, chunkIndex={}, "
                                + "subjectLinked={}, accepted=true", MDC.get("analysisId"), candidateIndex,
                        type, roleRetained, roleReasonCode, nameMatchingChunkIndices,
                        roleEvidenceChunkIndices, roleAttribution.roleTextChunkIndices(),
                        roleAttribution.matchCount(), chunkIndex, subjectLinked);
            } else {
                duplicates++;
                if (subjectLinked) subjectLinkedDuplicateCount++;
                logger.info("[METADATA-DIAGNOSTIC] Entity candidate dropped: analysisId={}, "
                                + "candidateIndex={}, type={}, roleRetained={}, subjectLinked={}, "
                                + "accepted=false, reasonCode=DUPLICATE", MDC.get("analysisId"),
                        candidateIndex, type, roleRetained, subjectLinked);
            }
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=entities, "
                        + "inputType=ARRAY, candidateCount={}, structureInvalidCount={}, evidenceRejectedCount={}, "
                        + "duplicateCount={}, overBudgetCount={}, acceptedCount={}, "
                        + "subjectLinkedCandidateCount={}, subjectLinkedAcceptedCount={}, "
                        + "subjectLinkedEvidenceRejectedCount={}, subjectLinkedChunkRejectedCount={}, "
                        + "subjectLinkedDuplicateCount={}, "
                        + "subjectLinkedOverBudgetCount={}",
                MDC.get("analysisId"), list.size(), structureInvalid, evidenceRejected, duplicates,
                overBudget, result.size(), subjectLinkedCandidateCount, subjectLinkedAcceptedCount,
                subjectLinkedEvidenceRejectedCount, subjectLinkedChunkRejectedCount,
                subjectLinkedDuplicateCount, subjectLinkedOverBudgetCount);
        return List.copyOf(result);
    }

    private List<String> subjectReferencesForDiagnostics(Object value) {
        if (value instanceof String subject && !subject.isBlank()) return List.of(subject.trim());
        if (value instanceof List<?> list) {
            return list.stream().filter(String.class::isInstance).map(String.class::cast)
                    .map(String::trim).filter(subject -> !subject.isEmpty()).toList();
        }
        return List.of();
    }

    private boolean isSubjectReference(String entityName, List<String> subjects) {
        return subjects.stream().anyMatch(subject -> sameReferenceName(entityName, subject));
    }

    private int countSubjectLinkedEntities(List<?> entities, int start, List<String> subjects) {
        int count = 0;
        for (int index = start; index < entities.size(); index++) {
            Object value = entities.get(index);
            if (value instanceof Map<?, ?> entity && entity.get("name") instanceof String name
                    && isSubjectReference(name, subjects)) count++;
        }
        return count;
    }

    private String entityNameRejectionReason(String name, String sourceText) {
        String normalized = name.trim();
        if (normalized.isEmpty()) return "NAME_EMPTY";
        if (normalized.length() > 180) return "NAME_TOO_LONG";
        if (!containsIgnoreCase(sourceText, normalized)) return "NAME_NOT_IN_SOURCE";
        return "NAME_REJECTED_OTHERWISE";
    }

    private String boundedString(Object value, int maxLength) {
        if (!(value instanceof String text)) return null;
        text = text.trim();
        return text.isEmpty() || text.length() > maxLength ? null : text;
    }

    private String enumValue(Object value, java.util.Set<String> allowed, String fallback) {
        if (!(value instanceof String text)) return fallback;
        String normalized = text.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return allowed.contains(normalized) ? normalized : fallback;
    }

    private List<String> languages(Object value) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=languages, "
                            + "stage=STRUCTURE_AND_BUDGET, inputType={}, candidateCount={}, structureInvalidCount={}, "
                            + "duplicateCount=0, overBudgetCount=0, acceptedCount=0",
                    MDC.get("analysisId"), valueType(value), valueCount(value), valueCount(value));
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int structureInvalid = 0;
        int duplicates = 0;
        int overBudget = 0;
        for (Object item : list) {
            if (!(item instanceof String language)) {
                structureInvalid++;
                continue;
            }
            String normalized = language.trim().replace('_', '-').toLowerCase(Locale.ROOT);
            if (normalized.matches("[a-z]{2,3}(-[a-z0-9]{2,8})*")) {
                if (result.contains(normalized)) duplicates++;
                else if (result.size() >= 5) overBudget++;
                else result.add(normalized);
            } else structureInvalid++;
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=languages, "
                        + "stage=STRUCTURE_AND_BUDGET, inputType=ARRAY, candidateCount={}, structureInvalidCount={}, "
                        + "duplicateCount={}, overBudgetCount={}, acceptedCount={}, configuredRetainLimit=5",
                MDC.get("analysisId"), list.size(), structureInvalid, duplicates, overBudget, result.size());
        return List.copyOf(result);
    }

    private List<String> verifiedSubjects(Object value, List<DocumentEntity> entities) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=document_subject, "
                            + "stage=REFERENCE_MATCH, inputType={}, candidateCount={}, acceptedEntityCount={}, "
                            + "matchedCount=0, unmatchedCount=0, structureInvalidCount={}, overBudgetCount=0, "
                            + "finalRetainedCount=0, reasonCode={}", MDC.get("analysisId"), valueType(value),
                    valueCount(value), entities.size(), valueCount(value), value == null ? "NO_CANDIDATE" : "STRUCTURE_MISMATCH");
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int emptyComparisonKey = 0;
        int invalidStructure = 0;
        int matched = 0;
        int matchedEntities = 0;
        int unmatched = 0;
        int matchedMoreThanOne = 0;
        int ambiguousFormalName = 0;
        int overBudget = 0;
        int index = 0;
        for (Object item : list) {
            if (result.size() >= 10) {
                overBudget += list.size() - index;
                break;
            }
            int candidateIndex = index;
            index++;
            if (item instanceof String proposed) {
                String comparisonValue = proposed.trim();
                if (comparisonValue.isEmpty()) {
                    emptyComparisonKey++;
                    logger.info("[METADATA-DIAGNOSTIC] Subject candidate evaluation: analysisId={}, "
                                    + "candidateIndex={}, comparisonKeyEmpty=true, accepted=false, "
                                    + "reasonCode=NORMALIZATION_EMPTY", MDC.get("analysisId"), candidateIndex);
                } else {
                    List<DocumentEntity> matches = entities.stream()
                            .filter(entity -> sameReferenceName(entity.name(), comparisonValue)).toList();
                    logger.info("[METADATA-DIAGNOSTIC] Subject candidate evaluation: analysisId={}, "
                                    + "candidateIndex={}, comparisonKeyEmpty=false, acceptedEntityMatchCount={}, "
                                    + "matchedEntityTypes={}, accepted={}", MDC.get("analysisId"), candidateIndex,
                            matches.size(), matches.stream().map(entity -> entity.type() == null
                                    ? "UNSPECIFIED" : entity.type()).toList(), matches.size() == 1);
                    if (matches.isEmpty()) unmatched++;
                    else {
                        matched++;
                        matchedEntities += matches.size();
                        if (matches.size() > 1) {
                            matchedMoreThanOne++;
                            ambiguousFormalName++;
                        } else {
                            String selected = matches.get(0).name();
                            if (!result.contains(selected)) result.add(selected);
                        }
                    }
                }
            } else {
                invalidStructure++;
                logger.info("[METADATA-DIAGNOSTIC] Subject candidate rejected: analysisId={}, "
                                + "candidateIndex={}, inputType={}, reasonCode=STRUCTURE_MISMATCH",
                        MDC.get("analysisId"), candidateIndex,
                        item == null ? "NULL" : item.getClass().getSimpleName());
            }
            if (result.size() >= 10) break;
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=document_subject, "
                        + "stage=REFERENCE_MATCH, inputType=ARRAY, candidateCount={}, acceptedEntityCount={}, "
                        + "comparisonKeyEmptyCount={}, matchLevel=FORMAL_NAME, matchedEntityCount={}, "
                        + "aliasLookup=SKIPPED_NO_OWNERSHIP_EVIDENCE, aliasMatchedEntityCount=0, "
                        + "matchedCount={}, unmatchedCount={}, matchedMultipleCount={}, "
                        + "structureInvalidCount={}, overBudgetCount={}, finalRetainedCount={}, reasonCode={}",
                MDC.get("analysisId"), list.size(), entities.size(), emptyComparisonKey,
                matchedEntities, matched, unmatched,
                matchedMoreThanOne, invalidStructure, overBudget, result.size(),
                invalidStructure > 0 ? "STRUCTURE_MISMATCH"
                        : emptyComparisonKey > 0 ? "NORMALIZATION_EMPTY"
                        : ambiguousFormalName > 0 ? "AMBIGUOUS_FORMAL_NAME"
                        : unmatched > 0 ? "REFERENCE_UNMATCHED"
                        : overBudget > 0 ? "DROPPED_BY_BUDGET" : "NONE");
        return List.copyOf(result);
    }

    /** 比较经证据校验的实体引用；NFC 仅折叠 Unicode 规范等价形式，大小写语义沿用 equalsIgnoreCase。 */
    private boolean sameReferenceName(String entityName, String proposedName) {
        if (entityName == null || proposedName == null) return false;
        String normalizedEntityName = Normalizer.normalize(entityName.trim(), Normalizer.Form.NFC);
        String normalizedProposedName = Normalizer.normalize(proposedName.trim(), Normalizer.Form.NFC);
        return normalizedEntityName.equalsIgnoreCase(normalizedProposedName);
    }

    /** 将无歧义的单个主体字符串归一为既有列表契约。 */
    private Object normalizeSubjects(Object value) {
        if (value instanceof String subject && !subject.isBlank()) return List.of(subject.trim());
        if (value == null || value instanceof List<?>) return value;
        logger.warn("Document metadata field rejected: analysisId={}, task=METADATA, "
                        + "fieldPath=document_subject, stage=NORMALIZATION, reasonCode=STRUCTURE_MISMATCH, type={}",
                MDC.get("analysisId"),
                value.getClass().getSimpleName());
        return List.of();
    }

    /** 仅将结构明确的适用范围数组映射为现有 applicability.dimensions 结构。 */
    private Map<?, ?> normalizeApplicability(Object value) {
        if (value instanceof Map<?, ?> map) return map;
        if (value instanceof List<?> list) {
            List<Map<?, ?>> dimensions = new ArrayList<>();
            int rejected = 0;
            for (Object item : list) {
                if (item instanceof Map<?, ?> dimension && dimension.get("dimension") instanceof String
                        && dimension.get("values") instanceof List<?>) dimensions.add(dimension);
                else if (item != null) rejected++;
            }
            logger.info("Metadata applicability shape normalized: analysisId={}, task=METADATA, "
                            + "fieldPath=applicability, stage=STRUCTURE_NORMALIZATION, inputType=ARRAY, "
                            + "candidateCount={}, mappedDimensionCount={}, structureInvalidCount={}, reasonCode={}",
                    MDC.get("analysisId"), list.size(), dimensions.size(), rejected,
                    rejected > 0 ? "STRUCTURE_MISMATCH" : "NONE");
            if (!list.isEmpty() && dimensions.isEmpty() && rejected > 0) return Map.of();
            return dimensions.isEmpty() ? Map.of() : Map.of("dimensions", dimensions);
        }
        logger.info("Metadata applicability shape rejected: analysisId={}, task=METADATA, "
                        + "fieldPath=applicability, stage=STRUCTURE_NORMALIZATION, inputType={}, "
                        + "candidateCount={}, reasonCode={}", MDC.get("analysisId"), valueType(value),
                valueCount(value), value == null ? "NO_CANDIDATE" : "STRUCTURE_MISMATCH");
        return Map.of();
    }

    private DocumentMetadata withCoverage(DocumentMetadata metadata, String coverage) {
        return new DocumentMetadata(metadata.title(), metadata.titleSource(), metadata.documentType(),
                metadata.languages(), metadata.topics(), metadata.keywords(), metadata.entities(),
                metadata.documentSubjects(), metadata.timeReferences(), metadata.applicabilityDimensions(),
                metadata.applicabilityConditions(), metadata.attributes(), coverage);
    }

    private boolean hasSubstantiveMetadata(DocumentMetadata metadata) {
        return metadata.documentType() != null && !"UNKNOWN".equals(metadata.documentType())
                || !metadata.languages().isEmpty() || !metadata.topics().isEmpty() || !metadata.keywords().isEmpty()
                || !metadata.entities().isEmpty() || !metadata.documentSubjects().isEmpty()
                || !metadata.timeReferences().isEmpty() || !metadata.applicabilityDimensions().isEmpty()
                || !metadata.applicabilityConditions().isEmpty() || !metadata.attributes().isEmpty();
    }

    private List<DocumentMetadata.TimeReference> timeReferences(Object value, String sourceText) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=time_references, "
                            + "stage=STRUCTURE_EVIDENCE_AND_BUDGET, inputType={}, candidateCount={}, "
                            + "structureInvalidCount={}, evidenceRejectedCount=0, duplicateCount=0, "
                            + "overBudgetCount=0, acceptedCount=0", MDC.get("analysisId"), valueType(value),
                    valueCount(value), valueCount(value));
            return List.of();
        }
        List<DocumentMetadata.TimeReference> result = new ArrayList<>();
        int structureInvalid = 0;
        int evidenceRejected = 0;
        int overBudget = 0;
        int index = 0;
        for (Object item : list) {
            if (result.size() >= 30) {
                overBudget += list.size() - index;
                break;
            }
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                structureInvalid++;
                continue;
            }
            Object rawValue = map.get("raw_text");
            if (!(rawValue instanceof String)) {
                structureInvalid++;
                continue;
            }
            String raw = verifiedString(rawValue, sourceText, 200);
            if (raw == null) {
                evidenceRejected++;
                continue;
            }
            String type = enumValue(map.get("type"), TIME_TYPES, "OTHER");
            String start = normalizedDate(map.get("normalized_start"));
            String end = normalizedDate(map.get("normalized_end"));
            if (start != null && !raw.contains(start.substring(0, 4))) start = null;
            if (end != null && !raw.contains(end.substring(0, 4))) end = null;
            if (end != null && start == null) end = null;
            String precision = enumValue(map.get("precision"),
                    java.util.Set.of("YEAR", "MONTH", "DAY", "RANGE", "UNKNOWN"), "UNKNOWN");
            if (end != null) precision = "RANGE";
            else if (start != null) {
                String actualPrecision = start.length() == 4 ? "YEAR"
                        : start.length() == 7 ? "MONTH" : "DAY";
                if (!actualPrecision.equals(precision)) precision = "UNKNOWN";
            } else precision = "UNKNOWN";
            result.add(new DocumentMetadata.TimeReference(type, raw, start, end, precision));
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath=time_references, "
                        + "stage=STRUCTURE_EVIDENCE_AND_BUDGET, inputType=ARRAY, candidateCount={}, "
                        + "structureInvalidCount={}, evidenceRejectedCount={}, duplicateCount=0, "
                        + "overBudgetCount={}, acceptedCount={}, configuredRetainLimit=30", MDC.get("analysisId"),
                list.size(), structureInvalid, evidenceRejected, overBudget, result.size());
        return List.copyOf(result);
    }

    private String normalizedDate(Object value) {
        if (!(value instanceof String text)) return null;
        text = text.trim();
        try {
            if (text.matches("\\d{4}")) return text;
            if (text.matches("\\d{4}-\\d{2}")) {
                java.time.YearMonth.parse(text);
                return text;
            }
            if (text.matches("\\d{4}-\\d{2}-\\d{2}")) {
                java.time.LocalDate.parse(text);
                return text;
            }
        } catch (java.time.DateTimeException ignored) {
            return null;
        }
        return null;
    }

    private List<DocumentMetadata.ApplicabilityDimension> applicabilityDimensions(Object value,
            String sourceText) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, "
                            + "fieldPath=applicability.dimensions, stage=STRUCTURE_EVIDENCE_AND_BUDGET, "
                            + "inputType={}, candidateCount={}, structureInvalidCount={}, "
                            + "evidenceRejectedCount=0, duplicateCount=0, overBudgetCount=0, acceptedCount=0",
                    MDC.get("analysisId"), valueType(value), valueCount(value), valueCount(value));
            return List.of();
        }
        List<DocumentMetadata.ApplicabilityDimension> result = new ArrayList<>();
        int structureInvalid = 0;
        int evidenceRejected = 0;
        int overBudget = 0;
        int index = 0;
        for (Object item : list) {
            if (result.size() >= 20) {
                overBudget += list.size() - index;
                break;
            }
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                structureInvalid++;
                continue;
            }
            String dimension = enumValue(map.get("dimension"), APPLICABILITY_DIMENSIONS, null);
            List<String> values = verifiedList(map.get("values"), sourceText, 20);
            if (dimension != null && !values.isEmpty())
                result.add(new DocumentMetadata.ApplicabilityDimension(dimension, values));
            else if (dimension == null) structureInvalid++;
            else evidenceRejected++;
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, "
                        + "fieldPath=applicability.dimensions, stage=STRUCTURE_EVIDENCE_AND_BUDGET, "
                        + "inputType=ARRAY, candidateCount={}, structureInvalidCount={}, evidenceRejectedCount={}, "
                        + "duplicateCount=0, overBudgetCount={}, acceptedCount={}, configuredRetainLimit=20",
                MDC.get("analysisId"), list.size(), structureInvalid, evidenceRejected, overBudget, result.size());
        return List.copyOf(result);
    }

    private Map<String, Object> merge(List<Map<String, Object>> results) {
        Map<String, Object> merged = new LinkedHashMap<>();
        Map<String, Object> attributes = new LinkedHashMap<>();
        List<Object> topics = new ArrayList<>();
        List<Object> keywords = new ArrayList<>();
        List<Object> entities = new ArrayList<>();
        List<Object> languages = new ArrayList<>();
        List<Object> subjects = new ArrayList<>();
        List<Object> times = new ArrayList<>();
        List<Object> applicabilityDimensions = new ArrayList<>();
        List<Object> applicabilityConditions = new ArrayList<>();
        int windowIndex = 0;
        for (Map<String, Object> result : results) {
            if (result == null) continue;
            for (String scalar : List.of("title", "title_source", "document_type")) {
                if (!merged.containsKey(scalar) && result.get(scalar) instanceof String value && !value.isBlank())
                    merged.put(scalar, value);
            }
            appendValues(languages, result.get("languages"));
            appendAndLogMerge(topics, result.get("topics"), "topics", windowIndex);
            appendAndLogMerge(keywords, result.get("keywords"), "keywords", windowIndex);
            appendAndLogMerge(entities, result.get("entities"), "entities", windowIndex);
            appendAndLogMerge(subjects, result.get("document_subject"), "document_subject", windowIndex);
            appendValues(times, result.get("time_references"));
            Map<?, ?> applicability = normalizeApplicability(result.get("applicability"));
            if (!applicability.isEmpty()) {
                appendValues(applicabilityDimensions, applicability.get("dimensions"));
                appendValues(applicabilityConditions, applicability.get("conditions"));
            }
            if (result.get("attributes") instanceof Map<?, ?> values) {
                values.forEach((key, attributeValue) -> {
                    if (key instanceof String field) {
                        List<Object> combined = new ArrayList<>();
                        appendValues(combined, attributes.get(field));
                        appendValues(combined, attributeValue);
                        if (combined.size() == 1) attributes.put(field, combined.get(0));
                        else if (!combined.isEmpty()) attributes.put(field, combined);
                    }
                });
            }
            windowIndex++;
        }
        if (!languages.isEmpty()) merged.put("languages", languages);
        if (!topics.isEmpty()) merged.put("topics", topics);
        if (!keywords.isEmpty()) merged.put("keywords", keywords);
        if (!entities.isEmpty()) merged.put("entities", entities);
        if (!subjects.isEmpty()) merged.put("document_subject", subjects);
        if (!times.isEmpty()) merged.put("time_references", times);
        if (!applicabilityDimensions.isEmpty() || !applicabilityConditions.isEmpty()) {
            Map<String, Object> applicability = new LinkedHashMap<>();
            if (!applicabilityDimensions.isEmpty()) applicability.put("dimensions", applicabilityDimensions);
            if (!applicabilityConditions.isEmpty()) applicability.put("conditions", applicabilityConditions);
            merged.put("applicability", applicability);
        }
        if (!attributes.isEmpty()) merged.put("attributes", attributes);
        return merged;
    }

    private void appendAndLogMerge(List<Object> target, Object value, String field, int windowIndex) {
        int before = target.size();
        int added = appendValues(target, value);
        int incoming = valueCount(value);
        logger.info("Metadata field merge observed: analysisId={}, task=METADATA, fieldPath={}, "
                        + "windowIndex={}, inputType={}, inputCount={}, countBefore={}, addedCount={}, "
                        + "duplicateOrMergedCount={}, countAfter={}", MDC.get("analysisId"), field, windowIndex,
                valueType(value), incoming, before, added, Math.max(0, incoming - added), target.size());
    }

    private int appendValues(List<Object> target, Object value) {
        int added = 0;
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (!target.contains(item)) {
                    target.add(item);
                    added++;
                }
            }
        } else if (value != null && !target.contains(value)) {
            target.add(value);
            added++;
        }
        return added;
    }

    private String verifiedString(Object value, String sourceText, int maxLength) {
        if (!(value instanceof String text)) return null;
        text = text.trim();
        if (text.isEmpty() || text.length() > maxLength || !containsIgnoreCase(sourceText, text)) return null;
        return text;
    }

    private List<String> verifiedList(Object value, String sourceText, int maxItems) {
        return verifiedList(value, sourceText, maxItems, 128);
    }

    private List<String> verifiedList(Object value, String sourceText, int maxItems, int maxLength) {
        if (!(value instanceof List<?> list)) return List.of();
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            String text = verifiedString(item, sourceText, maxLength);
            if (text != null && !result.contains(text) && result.size() < maxItems) result.add(text);
        }
        return List.copyOf(result);
    }

    /** 主题和关键词允许有限概括，但至少要与原文共享可核实术语或连续中文词片段。 */
    private List<String> verifiedConceptList(String field, Object value, String sourceText, int maxItems) {
        if (!(value instanceof List<?> list)) {
            logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath={}, "
                            + "stage=EVIDENCE_AND_BUDGET, inputType={}, candidateCount={}, structureInvalidCount={}, "
                            + "evidenceRejectedCount=0, duplicateCount=0, overBudgetCount=0, acceptedCount=0",
                    MDC.get("analysisId"), field, valueType(value), valueCount(value), valueCount(value));
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int structureInvalid = 0;
        int evidenceRejected = 0;
        int duplicates = 0;
        int overBudget = 0;
        for (Object item : list) {
            if (!(item instanceof String text)) {
                structureInvalid++;
                continue;
            }
            text = text.trim();
            if (text.isEmpty() || text.length() > 128 || !conceptSupported(text, sourceText)) {
                evidenceRejected++;
            } else if (result.contains(text)) {
                duplicates++;
            } else if (result.size() >= maxItems) {
                overBudget++;
            } else {
                result.add(text);
            }
        }
        logger.info("Metadata candidates processed: analysisId={}, task=METADATA, fieldPath={}, "
                        + "stage=EVIDENCE_AND_BUDGET, inputType=ARRAY, candidateCount={}, structureInvalidCount={}, "
                        + "evidenceRejectedCount={}, duplicateCount={}, overBudgetCount={}, acceptedCount={}, "
                        + "configuredRetainLimit={}", MDC.get("analysisId"), field, list.size(), structureInvalid,
                evidenceRejected, duplicates, overBudget, result.size(), maxItems);
        return List.copyOf(result);
    }

    private boolean conceptSupported(String concept, String sourceText) {
        String normalizedConcept = compact(concept);
        String normalizedSource = compact(sourceText);
        if (normalizedConcept.isEmpty() || normalizedSource.isEmpty()) return false;
        if (normalizedSource.contains(normalizedConcept)) return true;

        List<String> latinTerms = java.util.regex.Pattern.compile("[\\p{IsLatin}\\p{N}+#.]+")
                .matcher(concept.toLowerCase(Locale.ROOT)).results().map(java.util.regex.MatchResult::group)
                .filter(term -> term.length() > 1).distinct().toList();
        if (!latinTerms.isEmpty()
                && latinTerms.stream().anyMatch(term -> !compact(sourceText.toLowerCase(Locale.ROOT)).contains(compact(term))))
            return false;

        String chinese = concept.replaceAll("[^\\p{IsHan}]", "");
        if (chinese.length() < 3) return !latinTerms.isEmpty();
        List<String> bigrams = new ArrayList<>();
        for (int index = 0; index < chinese.length() - 1; index++) {
            String bigram = chinese.substring(index, index + 2);
            if (!bigrams.contains(bigram)) bigrams.add(bigram);
        }
        long matched = bigrams.stream().filter(normalizedSource::contains).count();
        return !bigrams.isEmpty() && matched >= Math.max(2, (long) Math.ceil(bigrams.size() * 0.6));
    }

    private String compact(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{IsAlphabetic}\\p{N}]", "");
    }

    private boolean containsIgnoreCase(String text, String candidate) {
        return text.toLowerCase(Locale.ROOT).contains(candidate.toLowerCase(Locale.ROOT));
    }

    /**
     * 用 Chunk 的原文偏移恢复唯一正文视图，消除 overlap 的重复文本；无法一致恢复时不做关系推断。
     */
    private ReconstructedSource reconstructSource(DocumentProcessingResult document) {
        int length = document.chunks().stream()
                .mapToInt(com.example.raglab.domain.DocumentChunk::endOffset).max().orElse(0);
        if (length == 0) return new ReconstructedSource("");
        char[] text = new char[length];
        boolean[] covered = new boolean[length];
        for (var chunk : document.chunks()) {
            if (chunk.endOffset() > length || chunk.content().length() != chunk.endOffset() - chunk.startOffset())
                return null;
            for (int offset = 0; offset < chunk.content().length(); offset++) {
                int position = chunk.startOffset() + offset;
                char value = chunk.content().charAt(offset);
                if (covered[position] && text[position] != value) return null;
                text[position] = value;
                covered[position] = true;
            }
        }
        // 有缺口时插入记录边界，禁止关系表达式跨越未覆盖的原文区域。
        for (int position = 0; position < length; position++) {
            if (!covered[position]) text[position] = '\n';
        }
        return new ReconstructedSource(new String(text));
    }

    /**
     * 仅认可原文中的明确主谓、任职/职责标记或同一结构化记录中的字段绑定。
     * Chunk 共现仅用于定位证据，不作为角色归属证据。
     */
    private RoleAttribution verifyRoleAttribution(String name, String role,
            ReconstructedSource source, DocumentProcessingResult document, List<?> rawEntities) {
        List<Integer> roleTextChunks = document.chunks().stream()
                .filter(chunk -> containsIgnoreCase(chunk.content(), role))
                .map(com.example.raglab.domain.DocumentChunk::index).distinct().sorted().toList();
        if (source == null) {
            return new RoleAttribution(false, "ROLE_RELATION_SOURCE_UNAVAILABLE", null,
                    List.of(), 0, roleTextChunks);
        }

        Map<String, RoleMatch> matches = new LinkedHashMap<>();
        boolean coOccursWithOtherEntity = false;
        String text = source.text();
        int segmentStart = 0;
        for (int position = 0; position <= text.length(); position++) {
            boolean boundary = position == text.length()
                    || position < text.length() && isEvidenceBoundary(text.charAt(position));
            if (!boundary) continue;
            int segmentEnd = position;
            if (segmentEnd > segmentStart) {
                String segment = text.substring(segmentStart, segmentEnd);
                if (containsIgnoreCase(segment, name) && containsIgnoreCase(segment, role)
                        && containsOtherEntityName(segment, name, rawEntities))
                    coOccursWithOtherEntity = true;
                for (RoleMatch match : explicitRoleMatches(segment, segmentStart, name, role)) {
                    matches.putIfAbsent(match.start() + ":" + match.end(), match);
                }
            }
            segmentStart = position + 1;
        }

        if (!matches.isEmpty()) {
            RoleMatch match = matches.values().iterator().next();
            List<Integer> evidenceChunks = document.chunks().stream()
                    .filter(chunk -> match.start() < chunk.endOffset() && match.end() > chunk.startOffset())
                    .map(com.example.raglab.domain.DocumentChunk::index).distinct().sorted().toList();
            String evidence = text.substring(match.start(), match.end()).trim();
            return new RoleAttribution(true, "ROLE_EXPLICITLY_LINKED", evidence,
                    evidenceChunks, matches.size(), roleTextChunks);
        }
        return new RoleAttribution(false,
                coOccursWithOtherEntity ? "ROLE_RELATION_AMBIGUOUS" : "ROLE_TEXT_PRESENT_BUT_NO_EXPLICIT_LINK",
                null, List.of(), 0, roleTextChunks);
    }

    private List<RoleMatch> explicitRoleMatches(String segment, int segmentOffset, String name, String role) {
        List<RoleMatch> matches = new ArrayList<>();
        String assignment = "(?:is|was|are|were|serves\\s+as|served\\s+as|acts\\s+as|acted\\s+as|"
                + "works\\s+as|worked\\s+as|holds\\s+(?:the\\s+)?role\\s+of|has\\s+(?:the\\s+)?role\\s+of|"
                + "is\\s+assigned\\s+(?:as|to)|was\\s+assigned\\s+(?:as|to)|"
                + "is\\s+appointed\\s+(?:as|to)|was\\s+appointed\\s+(?:as|to)|"
                + "担任|任职(?:为)?|作为|是|为|的(?:当前)?(?:角色|职务|职责)是)";
        String between = "(?:\\s|[,，:：])*" + assignment + "(?:\\s|[,，:：])*"
                + "(?:(?:the|a|an)\\s+)?";
        Pattern direct = Pattern.compile(Pattern.quote(name) + between + Pattern.quote(role),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Matcher matcher = direct.matcher(segment);
        while (matcher.find()) {
            int start = segmentOffset + matcher.start();
            int end = segmentOffset + matcher.end();
            matches.add(new RoleMatch(start, end));
        }

        // 支持显式的同记录字段绑定，如 Entity: X; Role: Y，不接受仅仅同段共现。
        String labels = "(?:(?:entity|subject|name|主体|对象|名称)\\s*[:：=]\\s*"
                + Pattern.quote(name) + "\\s*[,，;；|]\\s*(?:role|position|职位|角色|职责)\\s*[:：=]\\s*"
                + Pattern.quote(role) + "|(?:role|position|职位|角色|职责)\\s*[:：=]\\s*"
                + Pattern.quote(role) + "\\s*[,，;；|]\\s*(?:entity|subject|name|主体|对象|名称)\\s*[:：=]\\s*"
                + Pattern.quote(name) + ")";
        Matcher recordMatcher = Pattern.compile(labels, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                .matcher(segment);
        while (recordMatcher.find()) {
            matches.add(new RoleMatch(segmentOffset + recordMatcher.start(), segmentOffset + recordMatcher.end()));
        }
        return matches;
    }

    private boolean containsOtherEntityName(String segment, String currentName, List<?> rawEntities) {
        for (Object item : rawEntities) {
            if (!(item instanceof Map<?, ?> candidate) || !(candidate.get("name") instanceof String candidateName)
                    || candidateName.isBlank() || sameName(candidateName, currentName)) continue;
            if (containsIgnoreCase(segment, candidateName)) return true;
        }
        return false;
    }

    private boolean sameName(String left, String right) {
        String a = Normalizer.normalize(left.trim(), Normalizer.Form.NFC);
        String b = Normalizer.normalize(right.trim(), Normalizer.Form.NFC);
        return a.equalsIgnoreCase(b);
    }

    private boolean isEvidenceBoundary(char value) {
        return value == '.' || value == '!' || value == '?' || value == '。' || value == '！'
                || value == '？' || value == '\n' || value == '\r';
    }

    private record ReconstructedSource(String text) {}

    private record RoleMatch(int start, int end) {}

    private record RoleAttribution(boolean verified, String reasonCode, String evidence,
            List<Integer> chunkIndices, int matchCount, List<Integer> roleTextChunkIndices) {
        private RoleAttribution {
            chunkIndices = List.copyOf(chunkIndices);
            roleTextChunkIndices = List.copyOf(roleTextChunkIndices);
        }

        private static RoleAttribution notVerified(String reasonCode) {
            return new RoleAttribution(false, reasonCode, null, List.of(), 0, List.of());
        }
    }

    /**
     * 构造 Metadata 模型输入窗口。启用去重时只剔除 offset 已证明重复的 Chunk 前缀；
     * 无法完整、连续地重建原文时使用旧输入，避免静默遗漏正文。
     */
    MetadataSampleSet buildMetadataSamples(DocumentProcessingResult document, boolean deduplicateOverlap) {
        List<MetadataChunkText> originalChunks = document.chunks().stream()
                .map(chunk -> new MetadataChunkText(chunk.index(), chunk.content())).toList();
        List<String> legacyWindows = buildWindows(originalChunks);
        int legacySampleCharacters = totalCharacters(legacyWindows);
        if (!deduplicateOverlap) {
            return new MetadataSampleSet(legacyWindows, legacySampleCharacters, 0, false, "DISABLED");
        }

        UniqueChunkText unique = uniqueChunkText(document);
        if (unique.fallbackReason() != null) {
            return new MetadataSampleSet(legacyWindows, legacySampleCharacters, 0, false,
                    unique.fallbackReason());
        }
        List<String> windows = buildWindows(unique.chunks());
        return new MetadataSampleSet(windows, legacySampleCharacters, unique.overlapCharactersRemoved(), true, "NONE");
    }

    private UniqueChunkText uniqueChunkText(DocumentProcessingResult document) {
        if (document.characterCount() < 0) return UniqueChunkText.fallback("INVALID_DOCUMENT_LENGTH");
        List<MetadataChunkText> result = new ArrayList<>();
        StringBuilder reconstructed = new StringBuilder(document.characterCount());
        int previousIndex = -1;
        int removed = 0;
        for (var chunk : document.chunks()) {
            if (chunk.index() <= previousIndex) return UniqueChunkText.fallback("CHUNK_ORDER_INVALID");
            previousIndex = chunk.index();
            if (chunk.startOffset() < 0 || chunk.endOffset() < chunk.startOffset()
                    || chunk.endOffset() > document.characterCount()
                    || chunk.content().length() != chunk.endOffset() - chunk.startOffset()) {
                return UniqueChunkText.fallback("OFFSET_OUT_OF_RANGE");
            }
            if (chunk.content().isEmpty()) {
                if (chunk.startOffset() != reconstructed.length() || chunk.endOffset() != reconstructed.length())
                    return UniqueChunkText.fallback("EMPTY_CHUNK_OFFSET_MISMATCH");
                result.add(new MetadataChunkText(chunk.index(), ""));
                continue;
            }
            int coveredEnd = reconstructed.length();
            if (chunk.startOffset() > coveredEnd) return UniqueChunkText.fallback("OFFSET_GAP");
            if (chunk.endOffset() <= coveredEnd) return UniqueChunkText.fallback("OVERLAP_RANGE_INVALID");

            int overlap = coveredEnd - chunk.startOffset();
            if (overlap > chunk.content().length()) return UniqueChunkText.fallback("OVERLAP_RANGE_INVALID");
            if (overlap > 0) {
                String alreadyCovered = reconstructed.substring(chunk.startOffset(), coveredEnd);
                if (!alreadyCovered.equals(chunk.content().substring(0, overlap)))
                    return UniqueChunkText.fallback("OVERLAP_CONTENT_MISMATCH");
                removed += overlap;
            }
            String uniqueText = chunk.content().substring(overlap);
            reconstructed.append(uniqueText);
            if (reconstructed.length() != chunk.endOffset())
                return UniqueChunkText.fallback("OFFSET_RECONSTRUCTION_MISMATCH");
            result.add(new MetadataChunkText(chunk.index(), uniqueText));
        }
        if (reconstructed.length() != document.characterCount())
            return UniqueChunkText.fallback("INCOMPLETE_SOURCE_COVERAGE");
        return new UniqueChunkText(List.copyOf(result), removed, null);
    }

    private List<String> buildWindows(List<MetadataChunkText> chunks) {
        List<String> windows = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (MetadataChunkText chunk : chunks) {
            String header = "\n[Chunk " + chunk.index() + "]\n";
            String content = chunk.content();
            int offset = 0;
            while (offset < content.length()) {
                if (current.length() >= EXTRACTION_WINDOW_CHARACTERS) {
                    windows.add(current.toString());
                    current.setLength(0);
                }
                if (current.isEmpty()) current.append(header);
                int available = EXTRACTION_WINDOW_CHARACTERS - current.length();
                if (available <= 0) continue;
                int take = Math.min(available, content.length() - offset);
                current.append(content, offset, offset + take);
                offset += take;
            }
        }
        if (!current.isEmpty()) windows.add(current.toString());
        return windows;
    }

    private int totalCharacters(List<String> windows) {
        return windows.stream().mapToInt(String::length).sum();
    }

    record MetadataSampleSet(List<String> windows, int legacySampleCharacters,
            int overlapCharactersRemoved, boolean overlapDeduplicationApplied, String fallbackReason) {
        MetadataSampleSet {
            windows = List.copyOf(windows);
        }

        int sampleCharacters() {
            return windows.stream().mapToInt(String::length).sum();
        }

        double overlapDeduplicationRatio() {
            return legacySampleCharacters == 0 ? 0.0 : (double) overlapCharactersRemoved / legacySampleCharacters;
        }
    }

    private record MetadataChunkText(int index, String content) {}

    private record UniqueChunkText(List<MetadataChunkText> chunks, int overlapCharactersRemoved,
            String fallbackReason) {
        private static UniqueChunkText fallback(String reason) {
            return new UniqueChunkText(List.of(), 0, reason);
        }
    }

    private String safeReason(RuntimeException exception) {
        // 异常消息可能包含供应商回显的提示词或文档片段，日志只记录类型。
        return exception.getClass().getSimpleName();
    }

    private static final class SetOfReserved {
        private static final java.util.Set<String> VALUES = java.util.Set.of(
                "document_id", "document_version", "ingestion_id", "tenant_id", "knowledge_base_id", "owner_id",
                "file_name", "document_hash", "content_hash", "upload_time", "source_type", "source_ref",
                "mime_type", "title", "title_source", "document_type", "languages", "topics", "keywords",
                "entities", "document_subject", "time_references", "applicability", "coverage_status");

        private static boolean contains(String key) { return VALUES.contains(key); }
    }
}
