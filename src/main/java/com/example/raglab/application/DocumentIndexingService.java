package com.example.raglab.application;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkDocument;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Coordinates document processing, hashing, generation identity, and durable chunk storage. */
@Service
public class DocumentIndexingService {

    private static final Logger logger = LoggerFactory.getLogger(DocumentIndexingService.class);
    private static final int MAX_DOCUMENT_ID_LENGTH = 200;
    private static final int INGESTION_PARALLELISM = 3;
    private final ExecutorService ingestionExecutor = Executors.newFixedThreadPool(INGESTION_PARALLELISM,
            daemonThreadFactory());

    private final DocumentProcessingService processingService;
    private final ElasticsearchChunkStore chunkStore;
    private final DocumentIdentifierGenerator identifierGenerator;
    private final Sha256HashService hashService;
    private final DocumentMetadataStore metadataStore;
    private final DocumentIndexLock indexLock;
    private final EmbeddingService embeddingService;
    private final DocumentSummaryGenerator summaryGenerator;
    private final DocumentMetadataExtractor metadataExtractor;
    private final MetadataFieldRegistry metadataFieldRegistry;
    private final DocumentMetadataQuery metadataQuery;

    @Autowired
    public DocumentIndexingService(
            DocumentProcessingService processingService,
            ElasticsearchChunkStore chunkStore,
            DocumentIdentifierGenerator identifierGenerator,
            Sha256HashService hashService,
            DocumentMetadataStore metadataStore,
            DocumentIndexLock indexLock,
            EmbeddingService embeddingService,
            DocumentSummaryGenerator summaryGenerator,
            DocumentMetadataExtractor metadataExtractor,
            MetadataFieldRegistry metadataFieldRegistry,
            DocumentMetadataQuery metadataQuery) {
        this.processingService = processingService;
        this.chunkStore = chunkStore;
        this.identifierGenerator = identifierGenerator;
        this.hashService = hashService;
        this.metadataStore = metadataStore;
        this.indexLock = indexLock;
        this.embeddingService = embeddingService;
        this.summaryGenerator = summaryGenerator;
        this.metadataExtractor = metadataExtractor;
        this.metadataFieldRegistry = metadataFieldRegistry;
        this.metadataQuery = metadataQuery;
    }

    public DocumentIndexingService(DocumentProcessingService processingService,
            ElasticsearchChunkStore chunkStore, DocumentIdentifierGenerator identifierGenerator,
            Sha256HashService hashService, DocumentMetadataStore metadataStore,
            DocumentIndexLock indexLock, EmbeddingService embeddingService,
            DocumentSummaryGenerator summaryGenerator, DocumentMetadataExtractor metadataExtractor,
            MetadataFieldRegistry metadataFieldRegistry) {
        this(processingService, chunkStore, identifierGenerator, hashService, metadataStore,
                indexLock, embeddingService, summaryGenerator, metadataExtractor, metadataFieldRegistry, null);
    }

    /** Compatibility constructor retained for direct unit-test construction and existing callers. */
    public DocumentIndexingService(DocumentProcessingService processingService,
            ElasticsearchChunkStore chunkStore, DocumentIdentifierGenerator identifierGenerator,
            Sha256HashService hashService, DocumentMetadataStore metadataStore,
            DocumentIndexLock indexLock, EmbeddingService embeddingService,
            DocumentSummaryGenerator summaryGenerator) {
        this(processingService, chunkStore, identifierGenerator, hashService, metadataStore,
                indexLock, embeddingService, summaryGenerator, null, MetadataFieldRegistry.defaults(), null);
    }

    /** Rebuilds only the document summary from current indexed original chunks. */
    public DocumentSummaryRefreshResult regenerateSummary(String documentId) {
        if (documentId == null || documentId.isBlank())
            throw new IllegalArgumentException("documentId is required");
        if (metadataQuery == null)
            throw new IllegalStateException("Document summary regeneration is unavailable");
        try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(documentId)) {
            DocumentSummary current = metadataQuery.findDocument(documentId)
                    .orElseThrow(() -> new IllegalArgumentException("Document was not found"));
            if (current.currentIngestionId() == null || !"COMPLETED".equals(current.status()))
                throw new IllegalStateException("Document has no completed ingestion generation");
            List<ElasticsearchChunkDocument> generation = chunkStore.loadDocumentGeneration(documentId).stream()
                    .filter(chunk -> current.currentIngestionId().equals(chunk.ingestionId())).toList();
            ElasticsearchChunkDocument profile = generation.stream()
                    .filter(ElasticsearchChunkDocument::documentProfile).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Current document summary profile was not found"));
            List<com.example.raglab.domain.DocumentChunk> originalChunks = generation.stream()
                    .filter(chunk -> !chunk.documentProfile() && chunk.chunkIndex() >= 0)
                    .map(chunk -> new com.example.raglab.domain.DocumentChunk(chunk.chunkIndex(),
                            chunk.startOffset(), chunk.endOffset(), chunk.characterCount(), chunk.content(),
                            chunk.sourceReferences())).sorted(java.util.Comparator.comparingInt(
                                    com.example.raglab.domain.DocumentChunk::index)).toList();
            if (originalChunks.isEmpty()) throw new IllegalStateException("Current document has no original chunks");
            int characterCount = originalChunks.stream().mapToInt(chunk -> chunk.endOffset()).max().orElse(0);
            DocumentProcessingResult input = new DocumentProcessingResult(profile.fileName(), profile.documentType(),
                    characterCount, originalChunks.size(), 10_000, 0, originalChunks);
            SummaryGenerationResult summary = summaryGenerator.generate(input);
            java.util.Map<String, Object> systemMetadata = new java.util.LinkedHashMap<>(profile.systemMetadata());
            systemMetadata.put("summary_status", summary.status());
            systemMetadata.put("summary_coverage", summary.coverage());
            ElasticsearchChunkDocument updatedProfile = new ElasticsearchChunkDocument(profile.documentId(),
                    profile.ingestionId(), profile.fileName(), profile.documentType(), profile.documentHash(),
                    profile.chunkIndex(), profile.content(), profile.characterCount(), profile.startOffset(),
                    profile.endOffset(), profile.sourceReferences(), hashService.hashText(summary.summary()),
                    profile.indexedAt(), profile.schemaVersion(), profile.embedding(), profile.embeddingModelKey(),
                    summary.summary(), true, profile.documentMetadata(), profile.inheritedMetadata(),
                    profile.chunkMetadata(), profile.metadataFilter(), summary.summary(), systemMetadata,
                    profile.metadataDescription());
            chunkStore.replaceDocumentProfile(updatedProfile);
            if (!metadataStore.updateSummary(documentId, current.currentIngestionId(), summary.summary(),
                    summary.status(), summary.coverage(), Instant.now()))
                throw new IllegalStateException("The document generation changed during summary regeneration");
            logger.info("Document summary regenerated without rebuilding chunk embeddings: documentId={}, "
                            + "documentVersion={}, status={}, coverage={}, processedWindows={}/{}",
                    documentId, current.currentIngestionId(), summary.status(), summary.coverage(),
                    summary.processedWindows(), summary.totalWindows());
            return new DocumentSummaryRefreshResult(documentId, current.currentIngestionId(), summary.summary(),
                    summary.status(), summary.coverage(), summary.processedWindows(), summary.totalWindows());
        }
    }

    /** Processes and atomically replaces the indexed generation of one logical document. */
    public DocumentIndexingResult index(
            MultipartFile file,
            String requestedDocumentId,
            int maxCharacters,
            int overlapCharacters) {
        long uploadStartedNanos = System.nanoTime();
        String requestId = MDC.get("requestId");
        logger.info("Document upload preparation started: requestId={}, fileSizeBytes={}, contentType={}, "
                        + "chunkSize={}, overlap={}",
                requestId, file == null ? null : file.getSize(), file == null ? null : file.getContentType(),
                maxCharacters, overlapCharacters);
        long hashStartedNanos = System.nanoTime();
        String documentHash;
        try {
            documentHash = hashUploadedFile(file);
        } catch (RuntimeException exception) {
            logger.error("Document upload preparation failed: requestId={}, stage=FILE_HASH, "
                            + "exceptionType={}, elapsedMs={}", requestId,
                    exception.getClass().getSimpleName(), elapsedMs(uploadStartedNanos));
            throw exception;
        }
        logger.info("Document upload file hash completed: requestId={}, hashMs={}", requestId,
                elapsedMs(hashStartedNanos));

        long parseStartedNanos = System.nanoTime();
        DocumentProcessingResult processed;
        try {
            processed = processingService.preview(file, maxCharacters, overlapCharacters);
        } catch (RuntimeException exception) {
            logger.error("Document upload preparation failed: requestId={}, stage=PARSE_AND_CHUNK, "
                            + "exceptionType={}, elapsedMs={}", requestId,
                    exception.getClass().getSimpleName(), elapsedMs(uploadStartedNanos));
            throw exception;
        }
        logger.info("Document upload parse and chunking completed: requestId={}, documentType={}, "
                        + "characterCount={}, chunkCount={}, chunkSize={}, overlap={}, stageMs={}, totalMs={}",
                requestId, processed.documentType(), processed.characterCount(), processed.chunkCount(),
                processed.maxCharacters(), processed.overlapCharacters(), elapsedMs(parseStartedNanos),
                elapsedMs(uploadStartedNanos));
        return indexProcessed(processed, requestedDocumentId, documentHash,
                "UPLOAD", null, file.getContentType());
    }

    /** Commits already fetched and processed content through the normal ingestion lifecycle. */
    public DocumentIndexingResult indexProcessed(
            DocumentProcessingResult processed,
            String requestedDocumentId,
            String documentHash) {
        return indexProcessed(processed, requestedDocumentId, documentHash, "MANUAL", null, null);
    }

    /** 以调用入口提供的可信来源信息入库；URL 不包含认证信息时才作为来源引用保存。 */
    public DocumentIndexingResult indexProcessed(DocumentProcessingResult processed,
            String requestedDocumentId, String documentHash, String sourceType, String sourceRef,
            String mimeType) {
        if (processed == null || documentHash == null || documentHash.isBlank()) {
            throw new IllegalArgumentException("Processed document and document hash are required");
        }
        String documentId = resolveDocumentId(requestedDocumentId);
        try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(documentId)) {
            logger.info("Document indexing started: documentId={}, chunkCount={}, characterCount={}",
                    documentId, processed.chunkCount(), processed.characterCount());
            return indexWhileLocked(processed, documentId, documentHash, sourceType,
                    sanitizeSourceReference(sourceRef), mimeType);
        }
    }

    private DocumentIndexingResult indexWhileLocked(
            DocumentProcessingResult processed,
            String documentId,
            String documentHash,
            String sourceType,
            String sourceRef,
            String mimeType) {
        String ingestionId = identifierGenerator.newIngestionId();
        String requestId = org.slf4j.MDC.get("requestId");
        String indexingStage = "METADATA_BEGIN";
        long analysisStartedNanos = System.nanoTime();
        Instant indexedAt = Instant.now();
        long preparationStarted = System.nanoTime();
        java.util.concurrent.atomic.AtomicLong metadataElapsedMs = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong summaryElapsedMs = new java.util.concurrent.atomic.AtomicLong();
        long metadataSubmittedNanos = System.nanoTime();
        logger.info("Document analysis task submitted: analysisId={}, task=METADATA, requestIdPresent={}",
                ingestionId, requestId != null);
        CompletableFuture<DocumentMetadata> metadataFuture = CompletableFuture.supplyAsync(
                () -> withIngestionContext(documentId, ingestionId, requestId, analysisStartedNanos, () -> {
                    logger.info("Document analysis task started: analysisId={}, task=METADATA, queueMs={}",
                            ingestionId, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                    System.nanoTime() - metadataSubmittedNanos));
                    long started = System.nanoTime();
                    try {
                        return metadataExtractor == null ? DocumentMetadata.empty()
                                : metadataExtractor.extract(processed);
                    } finally {
                        metadataElapsedMs.set(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - started));
                        logger.info("Document analysis task ended: analysisId={}, task=METADATA, taskMs={}, "
                                        + "elapsedFromAnalysisMs={}", ingestionId, metadataElapsedMs.get(),
                                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                        System.nanoTime() - analysisStartedNanos));
                    }
                }),
                ingestionExecutor);
        long summarySubmittedNanos = System.nanoTime();
        logger.info("Document analysis task submitted: analysisId={}, task=SUMMARY, requestIdPresent={}",
                ingestionId, requestId != null);
        CompletableFuture<SummaryGenerationResult> summaryFuture = CompletableFuture.supplyAsync(
                () -> withIngestionContext(documentId, ingestionId, requestId, analysisStartedNanos, () -> {
                    logger.info("Document analysis task started: analysisId={}, task=SUMMARY, queueMs={}",
                            ingestionId, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                    System.nanoTime() - summarySubmittedNanos));
                    long started = System.nanoTime();
                    try {
                        return summaryGenerator.generate(processed);
                    } finally {
                        summaryElapsedMs.set(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - started));
                        logger.info("Document analysis task ended: analysisId={}, task=SUMMARY, taskMs={}, "
                                        + "elapsedFromAnalysisMs={}", ingestionId, summaryElapsedMs.get(),
                                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                        System.nanoTime() - analysisStartedNanos));
                    }
                }), ingestionExecutor);
        DocumentMetadata documentMetadata = joinIngestion(metadataFuture);
        SummaryGenerationResult summaryResult = joinIngestion(summaryFuture);
        logger.info("Document analysis tasks completed concurrently: documentId={}, metadataMs={}, summaryMs={}, "
                        + "wallMs={}, parallelism={}", documentId, metadataElapsedMs.get(), summaryElapsedMs.get(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - preparationStarted),
                INGESTION_PARALLELISM);
        String summary = summaryResult.summary();
        logger.info("Document profile prepared: analysisId={}, summaryCharacters={}, "
                        + "summaryStatus={}, summaryCoverage={}, summaryWindows={}/{}, "
                        + "metadataCoverage={}, metadataFieldCounts={}, "
                        + "metadataEntityCount={}, metadataTopicCount={}, metadataKeywordCount={}, metadataAttributeCount={}",
                ingestionId, summary.length(), summaryResult.status(), summaryResult.coverage(),
                summaryResult.processedWindows(), summaryResult.totalWindows(),
                documentMetadata.coverageStatus(),
                java.util.Map.of("entities", documentMetadata.entities().size(),
                        "subjects", documentMetadata.documentSubjects().size(),
                        "timeReferences", documentMetadata.timeReferences().size(),
                        "applicability", documentMetadata.applicabilityDimensions().size()
                                + documentMetadata.applicabilityConditions().size()),
                documentMetadata.entities().size(),
                documentMetadata.topics().size(), documentMetadata.keywords().size(),
                documentMetadata.attributes().size());
        String documentMetadataJson = serializeMetadata(documentMetadata);
        DocumentSystemMetadata systemMetadata = new DocumentSystemMetadata(documentId, ingestionId,
                sourceType, sourceRef, processed.fileName(), mimeType, indexedAt, documentHash);
        DocumentIngestionMetadata metadata = new DocumentIngestionMetadata(
                documentId, ingestionId, processed.fileName(), processed.documentType(),
                documentHash, processed.characterCount(), processed.chunkCount(), indexedAt, summary,
                documentMetadataJson, serializeSystemMetadata(systemMetadata),
                summaryResult.status(), summaryResult.coverage());

        long persistenceStartedNanos = System.nanoTime();
        long ingestionBeginStartedNanos = System.nanoTime();
        logger.info("Document ingestion record creation started: documentId={}, ingestionId={}",
                documentId, ingestionId);
        try {
            metadataStore.begin(metadata);
        } catch (RuntimeException exception) {
            logger.error("Document ingestion record creation failed: requestId={}, documentId={}, ingestionId={}, "
                            + "exceptionType={}, elapsedMs={}", requestId, documentId, ingestionId,
                    exception.getClass().getSimpleName(), elapsedMs(ingestionBeginStartedNanos), exception);
            throw exception;
        }
        logger.info("Document ingestion record created: documentId={}, ingestionId={}, status=PROCESSING, "
                        + "elapsedMs={}", documentId, ingestionId, elapsedMs(ingestionBeginStartedNanos));
        try {
            indexingStage = "EMBEDDING_CONFIGURATION";
            long embeddingConfigurationStartedNanos = System.nanoTime();
            boolean embeddingConfigured = embeddingService.configured();
            String embeddingModelKey = embeddingConfigured ? embeddingService.modelKey() : null;
            logger.info("Document embedding configuration resolved: documentId={}, ingestionId={}, "
                            + "configured={}, modelKeyPresent={}, resolutionMs={}, chunkCount={}, parallelism={}",
                    documentId, ingestionId, embeddingConfigured, embeddingModelKey != null,
                    elapsedMs(embeddingConfigurationStartedNanos), processed.chunkCount(), INGESTION_PARALLELISM);
            indexingStage = "CHUNK_EMBEDDING";
            logger.info("Document chunk embedding batch started: documentId={}, ingestionId={}, chunkCount={}, "
                            + "configured={}, parallelism={}", documentId, ingestionId, processed.chunkCount(),
                    embeddingConfigured, INGESTION_PARALLELISM);
            List<CompletableFuture<ElasticsearchChunkDocument>> chunkFutures = processed.chunks().stream()
                .map(chunk -> CompletableFuture.supplyAsync(() -> withIngestionContext(
                        documentId, ingestionId, requestId, analysisStartedNanos, () -> {
                    String contextPrefix = documentMetadata.contextPrefix(chunk.sourceReferences().stream()
                            .map(com.example.raglab.domain.SourceReference::sectionTitle)
                            .filter(java.util.Objects::nonNull).distinct().limit(5).toList());
                    String retrievalText = contextPrefix.isBlank() ? chunk.content()
                            : contextPrefix + "\n正文：" + chunk.content();
                    long embeddingStarted = System.nanoTime();
                    logger.info("Chunk embedding started: documentId={}, ingestionId={}, chunkIndex={}, "
                                    + "inputCharacters={}, configured={}", documentId, ingestionId, chunk.index(),
                            retrievalText.length(), embeddingConfigured);
                    List<Float> vector;
                    try {
                        vector = embeddingConfigured ? embeddingService.embed(retrievalText) : null;
                    } catch (RuntimeException exception) {
                        if (exception instanceof EmbeddingException) {
                            logger.error("Chunk embedding failed: documentId={}, ingestionId={}, chunkIndex={}, "
                                            + "exceptionType={}, rootCauseType={}, elapsedMs={}",
                                    documentId, ingestionId, chunk.index(), exception.getClass().getSimpleName(),
                                    rootCauseType(exception), elapsedMs(embeddingStarted));
                        } else {
                            logger.error("Chunk embedding failed: documentId={}, ingestionId={}, chunkIndex={}, "
                                            + "exceptionType={}, rootCauseType={}, elapsedMs={}",
                                    documentId, ingestionId, chunk.index(), exception.getClass().getSimpleName(),
                                    rootCauseType(exception), elapsedMs(embeddingStarted), exception);
                        }
                        throw exception;
                    }
                    logger.info("Chunk embedding completed: documentId={}, ingestionId={}, chunkIndex={}, "
                                    + "elapsedMs={}, configured={}", documentId, ingestionId, chunk.index(),
                            elapsedMs(embeddingStarted),
                            embeddingConfigured);
                    return new ElasticsearchChunkDocument(
                        documentId,
                        ingestionId,
                        processed.fileName(),
                        processed.documentType(),
                        documentHash,
                        chunk.index(),
                        chunk.content(),
                        chunk.characterCount(),
                        chunk.startOffset(),
                        chunk.endOffset(),
                        chunk.sourceReferences(),
                        hashService.hashText(chunk.content()),
                        indexedAt,
                        ElasticsearchChunkDocument.SCHEMA_VERSION,
                        vector,
                        embeddingModelKey, null, false, java.util.Map.of(),
                        documentMetadata.inheritedValues(metadataFieldRegistry),
                        documentMetadata.chunkValues(chunk.content(), chunk.sourceReferences()),
                        documentMetadata.filterValues(metadataFieldRegistry), retrievalText, systemMetadata.toMap());
                }), ingestionExecutor)).toList();
            long embeddingJoinStartedNanos = System.nanoTime();
            logger.info("Document waiting for chunk embeddings: documentId={}, ingestionId={}, "
                            + "expectedChunkCount={}", documentId, ingestionId, chunkFutures.size());
            List<ElasticsearchChunkDocument> chunks = chunkFutures.stream()
                    .map(this::joinIngestion).collect(java.util.stream.Collectors.toCollection(
                            java.util.ArrayList::new));
            logger.info("Document chunk embedding batch completed: documentId={}, ingestionId={}, "
                            + "completedChunkCount={}, waitMs={}", documentId, ingestionId, chunks.size(),
                    elapsedMs(embeddingJoinStartedNanos));
            chunks.add(new ElasticsearchChunkDocument(documentId, ingestionId,
                    processed.fileName(), processed.documentType(), documentHash,
                    -1, "", 0, 0, 0, List.of(), hashService.hashText(summary), indexedAt,
                    ElasticsearchChunkDocument.SCHEMA_VERSION, null, null, summary, true,
                    documentMetadata.toMap(), java.util.Map.of(), java.util.Map.of(),
                    documentMetadata.filterValues(metadataFieldRegistry), summary,
                    summarySystemMetadata(systemMetadata, summaryResult),
                    documentMetadata.retrievalDescription()));
            indexingStage = "ELASTICSEARCH_BULK_WRITE";
            long indexWriteStartedNanos = System.nanoTime();
            logger.info("Document search index write started: documentId={}, ingestionId={}, "
                            + "recordCount={}, chunkRecordCount={}, profileRecordCount={}",
                    documentId, ingestionId, chunks.size(), processed.chunkCount(), 1);
            chunkStore.replaceDocumentChunks(documentId, ingestionId, chunks);
            logger.info("Document search index write completed: documentId={}, ingestionId={}, "
                            + "recordCount={}, elapsedMs={}", documentId, ingestionId, chunks.size(),
                    elapsedMs(indexWriteStartedNanos));
        } catch (RuntimeException exception) {
            logger.error("Document indexing stage failed: requestId={}, documentId={}, ingestionId={}, "
                            + "stage={}, exceptionType={}, rootCauseType={}, elapsedMs={}",
                    requestId, documentId, ingestionId, indexingStage, exception.getClass().getSimpleName(),
                    rootCauseType(exception), elapsedMs(analysisStartedNanos), exception);
            recordFailure(metadata, exception);
            throw exception;
        }
        logger.info("Document ingestion completion update started: documentId={}, ingestionId={}",
                documentId, ingestionId);
        metadataStore.complete(metadata, Instant.now());
        logger.info("Document ingestion completion update finished: documentId={}, ingestionId={}, status=COMPLETED",
                documentId, ingestionId);
        long persistenceMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - persistenceStartedNanos);
        logger.info("Document indexing completed: documentId={}, ingestionId={}, chunkCount={}, "
                        + "summaryCharacters={}, summaryStatus={}, summaryCoverage={}, metadataEntityCount={}, "
                        + "persistenceMs={}, documentAnalysisTotalMs={}",
                documentId, ingestionId, processed.chunkCount(), summary.length(), summaryResult.status(),
                summaryResult.coverage(), documentMetadata.entities().size(), persistenceMs,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - analysisStartedNanos));
        logger.info("Document summary content persisted: documentId={}, ingestionId={}, summary={}",
                documentId, ingestionId, summary);
        return new DocumentIndexingResult(
                documentId,
                ingestionId,
                processed.fileName(),
                processed.documentType(),
                documentHash,
                processed.characterCount(),
                processed.chunkCount(),
                indexedAt,
                summary,
                summaryResult.status(),
                summaryResult.coverage());
    }

    private static java.util.concurrent.ThreadFactory daemonThreadFactory() {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, "document-ingestion-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** 将文档和入库批次标识传递到异步任务日志，便于把模型请求与上传请求关联。 */
    private <T> T withIngestionContext(String documentId, String ingestionId, Supplier<T> action) {
        return withIngestionContext(documentId, ingestionId, null, 0, action);
    }

    private <T> T withIngestionContext(String documentId, String ingestionId, String requestId,
            long analysisStartedNanos, Supplier<T> action) {
        String previousDocumentId = MDC.get("documentId");
        String previousIngestionId = MDC.get("ingestionId");
        String previousAnalysisId = MDC.get("analysisId");
        String previousAnalysisStart = MDC.get("analysisStartNanos");
        String previousRequestId = MDC.get("requestId");
        MDC.put("documentId", documentId);
        MDC.put("ingestionId", ingestionId);
        MDC.put("analysisId", ingestionId);
        if (analysisStartedNanos > 0) MDC.put("analysisStartNanos", Long.toString(analysisStartedNanos));
        else MDC.remove("analysisStartNanos");
        if (requestId == null) MDC.remove("requestId");
        else MDC.put("requestId", requestId);
        try {
            return action.get();
        } finally {
            restoreMdc("documentId", previousDocumentId);
            restoreMdc("ingestionId", previousIngestionId);
            restoreMdc("analysisId", previousAnalysisId);
            restoreMdc("analysisStartNanos", previousAnalysisStart);
            restoreMdc("requestId", previousRequestId);
        }
    }

    private void restoreMdc(String key, String value) {
        if (value == null) MDC.remove(key);
        else MDC.put(key, value);
    }

    private <T> T joinIngestion(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw exception;
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdownIngestionExecutor() {
        ingestionExecutor.shutdownNow();
    }

    private String safeMessage(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private void recordFailure(DocumentIngestionMetadata metadata, RuntimeException indexingFailure) {
        try {
            metadataStore.fail(metadata, Instant.now(), safeMessage(indexingFailure));
            logger.error("Document ingestion marked failed: documentId={}, ingestionId={}, "
                            + "failureType={}, rootCauseType={}", metadata.documentId(), metadata.ingestionId(),
                    indexingFailure.getClass().getSimpleName(), rootCauseType(indexingFailure));
        } catch (RuntimeException metadataFailure) {
            indexingFailure.addSuppressed(metadataFailure);
            logger.error("Document ingestion failure status could not be persisted: documentId={}, ingestionId={}, "
                            + "failureType={}, statusWriteExceptionType={}", metadata.documentId(),
                    metadata.ingestionId(), indexingFailure.getClass().getSimpleName(),
                    metadataFailure.getClass().getSimpleName(), metadataFailure);
        }
    }

    private long elapsedMs(long startedNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private String rootCauseType(Throwable exception) {
        Throwable root = exception;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getClass().getSimpleName();
    }

    private String resolveDocumentId(String requestedDocumentId) {
        if (requestedDocumentId == null || requestedDocumentId.isBlank()) {
            return identifierGenerator.newDocumentId();
        }
        String documentId = requestedDocumentId.trim();
        if (documentId.length() > MAX_DOCUMENT_ID_LENGTH) {
            throw new IllegalArgumentException("documentId must not exceed 200 characters");
        }
        return documentId;
    }

    private String hashUploadedFile(MultipartFile file) {
        try {
            return hashService.hashBytes(file.getBytes());
        } catch (IOException exception) {
            throw new IllegalArgumentException("The document could not be read", exception);
        }
    }

    private String serializeMetadata(DocumentMetadata metadata) {
        if (metadata.isEmpty()) return null;
        try {
            return new tools.jackson.databind.json.JsonMapper().writeValueAsString(metadata.toMap());
        } catch (RuntimeException exception) {
            logger.warn("Document metadata serialization skipped: type={}",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private String serializeSystemMetadata(DocumentSystemMetadata metadata) {
        try {
            return new tools.jackson.databind.json.JsonMapper().writeValueAsString(metadata.toMap());
        } catch (RuntimeException exception) {
            logger.warn("Document system metadata serialization failed: type={}",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private java.util.Map<String, Object> summarySystemMetadata(
            DocumentSystemMetadata metadata, SummaryGenerationResult summary) {
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>(metadata.toMap());
        values.put("summary_status", summary.status());
        values.put("summary_coverage", summary.coverage());
        return java.util.Map.copyOf(values);
    }

    private String sanitizeSourceReference(String sourceRef) {
        if (sourceRef == null || sourceRef.isBlank()) return null;
        try {
            java.net.URI uri = java.net.URI.create(sourceRef.trim());
            if (uri.getScheme() == null || uri.getHost() == null) return null;
            // 系统 Metadata 只保留可信来源站点；丢弃 user-info、路径、查询参数和片段，避免保存签名地址。
            return new java.net.URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
                    null, null, null).toASCIIString();
        } catch (java.net.URISyntaxException | IllegalArgumentException exception) {
            logger.warn("Document source reference was omitted because it is not a safe absolute URL");
            return null;
        }
    }

}
