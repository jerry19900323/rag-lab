package com.example.raglab.application;

import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkDocument;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
    private final ExecutorService ingestionExecutor;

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
            DocumentMetadataQuery metadataQuery,
            @org.springframework.beans.factory.annotation.Value("${rag.indexing.executor-queue-capacity:64}")
                    int ingestionQueueCapacity) {
        if (ingestionQueueCapacity < 1 || ingestionQueueCapacity > 10_000)
            throw new IllegalArgumentException("ingestion executor queue capacity must be 1 to 10000");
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
        this.ingestionExecutor = new ThreadPoolExecutor(INGESTION_PARALLELISM, INGESTION_PARALLELISM,
                0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(ingestionQueueCapacity),
                daemonThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    public DocumentIndexingService(DocumentProcessingService processingService,
            ElasticsearchChunkStore chunkStore, DocumentIdentifierGenerator identifierGenerator,
            Sha256HashService hashService, DocumentMetadataStore metadataStore,
            DocumentIndexLock indexLock, EmbeddingService embeddingService,
            DocumentSummaryGenerator summaryGenerator, DocumentMetadataExtractor metadataExtractor,
            MetadataFieldRegistry metadataFieldRegistry, DocumentMetadataQuery metadataQuery) {
        this(processingService, chunkStore, identifierGenerator, hashService, metadataStore, indexLock,
                embeddingService, summaryGenerator, metadataExtractor, metadataFieldRegistry, metadataQuery, 64);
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
            List<ElasticsearchChunkDocument> generation = chunkStore.loadDocumentGeneration(
                    documentId, current.currentIngestionId()).stream()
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
        return index(file, requestedDocumentId, maxCharacters, overlapCharacters, null);
    }

    public DocumentIndexingResult index(MultipartFile file, String requestedDocumentId,
            int maxCharacters, int overlapCharacters, String knowledgeBaseId) {
        return indexPrepared(prepareUpload(file, maxCharacters, overlapCharacters),
                requestedDocumentId, knowledgeBaseId);
    }

    /** Completes fast file work before an upload is handed to a background worker. */
    public PreparedUpload prepareUpload(MultipartFile file, int maxCharacters, int overlapCharacters) {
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
        return new PreparedUpload(processed, documentHash, file.getContentType());
    }

    public DocumentIndexingResult indexPrepared(PreparedUpload upload, String requestedDocumentId,
            String knowledgeBaseId) {
        return indexProcessed(upload.processed(), requestedDocumentId, upload.documentHash(),
                "UPLOAD", null, upload.mimeType(), knowledgeBaseId);
    }

    /** Makes a queued upload visible in the document list before model requests begin. */
    public DocumentIngestionMetadata beginAsync(PreparedUpload upload, String documentId,
            String knowledgeBaseId) {
        return beginAsync(upload, documentId, knowledgeBaseId, false);
    }

    public DocumentIngestionMetadata beginAsync(PreparedUpload upload, String documentId,
            String knowledgeBaseId, boolean requireExisting) {
        DocumentProcessingResult processed = upload.processed();
        DocumentIngestionMetadata reservation = new DocumentIngestionMetadata(documentId,
                identifierGenerator.newIngestionId(), processed.fileName(), processed.documentType(),
                upload.documentHash(), processed.characterCount(), processed.chunkCount(), Instant.now(),
                null, null, null, null, null, knowledgeBaseId);
        try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(documentId)) {
            if (requireExisting) {
                DocumentSummary current = metadataQuery.findDocument(documentId)
                        .orElseThrow(() -> new DocumentNotFoundException(documentId));
                if (!java.util.Objects.equals(knowledgeBaseId, current.knowledgeBaseId()))
                    throw new DocumentIndexingConflictException(documentId);
            }
            requireNotProcessing(documentId);
            metadataStore.begin(reservation);
        }
        return reservation;
    }

    public DocumentIndexingResult indexPreparedAsync(PreparedUpload upload,
            DocumentIngestionMetadata reservation) {
        try {
            try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(reservation.documentId())) {
                return indexWhileLocked(upload.processed(), reservation.documentId(),
                        upload.documentHash(), "UPLOAD", null, upload.mimeType(),
                        reservation.knowledgeBaseId(), reservation);
            }
        } catch (RuntimeException failure) {
            recordFailure(reservation, failure);
            throw failure;
        }
    }

    public void failAsync(DocumentIngestionMetadata reservation, RuntimeException failure) {
        recordFailure(reservation, failure);
    }

    public record PreparedUpload(DocumentProcessingResult processed, String documentHash, String mimeType) {}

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
        return indexProcessed(processed, requestedDocumentId, documentHash, sourceType, sourceRef, mimeType, null);
    }

    public DocumentIndexingResult indexProcessed(DocumentProcessingResult processed,
            String requestedDocumentId, String documentHash, String sourceType, String sourceRef,
            String mimeType, String knowledgeBaseId) {
        if (processed == null || documentHash == null || documentHash.isBlank()) {
            throw new IllegalArgumentException("Processed document and document hash are required");
        }
        String documentId = resolveDocumentId(requestedDocumentId);
        try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(documentId)) {
            requireNotProcessing(documentId);
            logger.info("Document indexing started: documentId={}, chunkCount={}, characterCount={}",
                    documentId, processed.chunkCount(), processed.characterCount());
            return indexWhileLocked(processed, documentId, documentHash, sourceType,
                    sanitizeSourceReference(sourceRef), mimeType, knowledgeBaseId, null);
        }
    }

    private void requireNotProcessing(String documentId) {
        if (metadataQuery != null && metadataQuery.findDocument(documentId)
                .map(current -> "PROCESSING".equals(current.status())).orElse(false))
            throw new DocumentIndexingConflictException(documentId);
    }

    private DocumentIndexingResult indexWhileLocked(
            DocumentProcessingResult processed,
            String documentId,
            String documentHash,
            String sourceType,
            String sourceRef,
            String mimeType,
            String knowledgeBaseId,
            DocumentIngestionMetadata reservation) {
        String ingestionId = reservation == null ? identifierGenerator.newIngestionId()
                : reservation.ingestionId();
        String requestId = org.slf4j.MDC.get("requestId");
        String indexingStage = "METADATA_BEGIN";
        long analysisStartedNanos = System.nanoTime();
        Instant indexedAt = reservation == null ? Instant.now() : reservation.startedAt();
        long preparationStarted = System.nanoTime();
        java.util.concurrent.atomic.AtomicLong metadataElapsedMs = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong summaryElapsedMs = new java.util.concurrent.atomic.AtomicLong();
        long metadataSubmittedNanos = System.nanoTime();
        logger.info("Document analysis task submitted: analysisId={}, task=METADATA, requestIdPresent={}",
                ingestionId, requestId != null);
        CompletableFuture<DocumentMetadata> metadataFuture = submitIngestion(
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
                }));
        long summarySubmittedNanos = System.nanoTime();
        logger.info("Document analysis task submitted: analysisId={}, task=SUMMARY, requestIdPresent={}",
                ingestionId, requestId != null);
        CompletableFuture<SummaryGenerationResult> summaryFuture = submitIngestion(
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
                }));
        DocumentMetadata documentMetadata;
        try {
            documentMetadata = joinIngestion(metadataFuture);
        } catch (RuntimeException failure) {
            summaryFuture.cancel(true);
            throw failure;
        }
        logger.info("Document metadata analysis completed; summary may continue during embedding: documentId={}, "
                        + "metadataMs={}, elapsedFromAnalysisMs={}, summaryDone={}, metadataCoverage={}, "
                        + "parallelism={}", documentId, metadataElapsedMs.get(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - preparationStarted),
                summaryFuture.isDone(), documentMetadata.coverageStatus(), INGESTION_PARALLELISM);
        String documentMetadataJson = serializeMetadata(documentMetadata);
        DocumentSystemMetadata systemMetadata = new DocumentSystemMetadata(documentId, ingestionId,
                sourceType, sourceRef, processed.fileName(), mimeType, indexedAt, documentHash);
        DocumentIngestionMetadata ingestionMetadata = new DocumentIngestionMetadata(
                documentId, ingestionId, processed.fileName(), processed.documentType(),
                documentHash, processed.characterCount(), processed.chunkCount(), indexedAt, null,
                documentMetadataJson, serializeSystemMetadata(systemMetadata), null, null, knowledgeBaseId);

        long persistenceStartedNanos = System.nanoTime();
        long ingestionBeginStartedNanos = System.nanoTime();
        logger.info("Document ingestion record creation started: documentId={}, ingestionId={}",
                documentId, ingestionId);
        try {
            if (reservation == null) metadataStore.begin(ingestionMetadata);
        } catch (RuntimeException exception) {
            summaryFuture.cancel(true);
            logger.error("Document ingestion record creation failed: requestId={}, documentId={}, ingestionId={}, "
                            + "exceptionType={}, elapsedMs={}", requestId, documentId, ingestionId,
                    exception.getClass().getSimpleName(), elapsedMs(ingestionBeginStartedNanos), exception);
            throw exception;
        }
        logger.info("Document ingestion record created: documentId={}, ingestionId={}, status=PROCESSING, "
                        + "elapsedMs={}", documentId, ingestionId, elapsedMs(ingestionBeginStartedNanos));
        SummaryGenerationResult summaryResult;
        try {
            indexingStage = "EMBEDDING_CONFIGURATION";
            long embeddingConfigurationStartedNanos = System.nanoTime();
            EmbeddingService.IndexingSession embeddingSession = embeddingService.openIndexingSession();
            boolean embeddingConfigured = embeddingSession.configured();
            String embeddingModelKey = embeddingConfigured ? embeddingSession.modelKey() : null;
            logger.info("Document embedding configuration resolved: documentId={}, ingestionId={}, "
                            + "configured={}, modelKeyPresent={}, resolutionMs={}, chunkCount={}, parallelism={}",
                    documentId, ingestionId, embeddingConfigured, embeddingModelKey != null,
                    elapsedMs(embeddingConfigurationStartedNanos), processed.chunkCount(), INGESTION_PARALLELISM);
            indexingStage = "CHUNK_EMBEDDING";
            logger.info("Document chunk embedding batch started: documentId={}, ingestionId={}, chunkCount={}, "
                            + "configured={}, parallelism={}", documentId, ingestionId, processed.chunkCount(),
                    embeddingConfigured, INGESTION_PARALLELISM);
            List<Callable<IndexedChunk>> chunkTasks = new java.util.ArrayList<>(processed.chunkCount());
            int chunkOrder = 0;
            for (com.example.raglab.domain.DocumentChunk chunk : processed.chunks()) {
                int resultOrder = chunkOrder++;
                chunkTasks.add(() -> withIngestionContext(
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
                        vector = embeddingConfigured ? embeddingSession.embed(retrievalText) : null;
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
                    ElasticsearchChunkDocument indexedChunk = new ElasticsearchChunkDocument(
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
                    return new IndexedChunk(resultOrder, indexedChunk);
                }));
            }
            long embeddingJoinStartedNanos = System.nanoTime();
            logger.info("Document waiting for chunk embeddings: documentId={}, ingestionId={}, "
                            + "expectedChunkCount={}, executionMode=BOUNDED_COMPLETION_ORDER, maxInFlight={}",
                    documentId, ingestionId, chunkTasks.size(), INGESTION_PARALLELISM);
            List<ElasticsearchChunkDocument> chunks = collectChunkEmbeddings(
                    chunkTasks, documentId, ingestionId, summaryFuture);
            logger.info("Document chunk embedding batch completed: documentId={}, ingestionId={}, "
                            + "completedChunkCount={}, waitMs={}", documentId, ingestionId, chunks.size(),
                    elapsedMs(embeddingJoinStartedNanos));
            summaryResult = joinIngestion(summaryFuture);
            logger.info("Document analysis tasks completed concurrently: documentId={}, metadataMs={}, summaryMs={}, "
                            + "wallMs={}, summaryCompletedAfterEmbedding={}, parallelism={}", documentId,
                    metadataElapsedMs.get(), summaryElapsedMs.get(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - preparationStarted),
                    summaryFuture.isDone(), INGESTION_PARALLELISM);
            String summary = summaryResult.summary();
            logger.info("Document profile prepared: analysisId={}, summaryCharacters={}, "
                            + "summaryStatus={}, summaryCoverage={}, summaryWindows={}/{}, "
                            + "metadataCoverage={}, metadataFieldCounts={}, metadataEntityCount={}, "
                            + "metadataTopicCount={}, metadataKeywordCount={}, metadataAttributeCount={}",
                    ingestionId, summary.length(), summaryResult.status(), summaryResult.coverage(),
                    summaryResult.processedWindows(), summaryResult.totalWindows(),
                    documentMetadata.coverageStatus(),
                    java.util.Map.of("entities", documentMetadata.entities().size(),
                            "subjects", documentMetadata.documentSubjects().size(),
                            "timeReferences", documentMetadata.timeReferences().size(),
                            "applicability", documentMetadata.applicabilityDimensions().size()
                                    + documentMetadata.applicabilityConditions().size()),
                    documentMetadata.entities().size(), documentMetadata.topics().size(),
                    documentMetadata.keywords().size(), documentMetadata.attributes().size());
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
            summaryFuture.cancel(true);
            if (reservation == null) recordFailure(ingestionMetadata, exception);
            throw exception;
        }
        logger.info("Document ingestion completion update started: documentId={}, ingestionId={}",
                documentId, ingestionId);
        String summary = summaryResult.summary();
        DocumentIngestionMetadata completedMetadata = new DocumentIngestionMetadata(
                documentId, ingestionId, processed.fileName(), processed.documentType(), documentHash,
                processed.characterCount(), processed.chunkCount(), indexedAt, summary,
                documentMetadataJson, serializeSystemMetadata(systemMetadata),
                summaryResult.status(), summaryResult.coverage());
        try {
            metadataStore.complete(completedMetadata, Instant.now());
        } catch (RuntimeException failure) {
            // A commit error can be ambiguous. Never remove a generation that MySQL made current.
            try {
                if (metadataQuery != null && metadataQuery.findDocument(documentId)
                        .map(current -> !ingestionId.equals(current.currentIngestionId())).orElse(false))
                    chunkStore.deleteGeneration(documentId, ingestionId);
            } catch (RuntimeException cleanupFailure) {
                logger.warn("Unpublished ES generation cleanup deferred: documentId={}, ingestionId={}",
                        documentId, ingestionId, cleanupFailure);
            }
            throw failure;
        }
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
        logger.info("Document summary persisted: documentId={}, ingestionId={}, summaryCharacters={}",
                documentId, ingestionId, summary.length());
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
                summaryResult.coverage(),
                knowledgeBaseId);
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

    private <T> CompletableFuture<T> submitIngestion(Supplier<T> task) {
        try {
            return CompletableFuture.supplyAsync(task, ingestionExecutor);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            logger.warn("Document analysis queue is full; running the required analysis task on its caller: "
                            + "requestId={}, analysisId={}, queueCapacityBounded=true",
                    MDC.get("requestId"), MDC.get("ingestionId"));
            try {
                return CompletableFuture.completedFuture(task.get());
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }

    /**
     * Collects embedding results as they finish so a failed request is noticed promptly.
     * The returned list retains the original chunk order, regardless of worker completion order.
     */
    private List<ElasticsearchChunkDocument> collectChunkEmbeddings(
            List<Callable<IndexedChunk>> tasks,
            String documentId,
            String ingestionId,
            CompletableFuture<SummaryGenerationResult> summaryFuture) {
        ExecutorCompletionService<IndexedChunk> completionService =
                new ExecutorCompletionService<>(ingestionExecutor);
        List<Future<IndexedChunk>> submitted = new java.util.ArrayList<>(tasks.size());
        int expectedCount = tasks.size();
        List<ElasticsearchChunkDocument> ordered = new java.util.ArrayList<>(
                java.util.Collections.nCopies(expectedCount, null));
        try {
            int nextTask = 0;
            while (nextTask < expectedCount && submitted.size() < INGESTION_PARALLELISM) {
                submitted.add(completionService.submit(tasks.get(nextTask++)));
            }
            int completed = 0;
            while (completed < expectedCount) {
                Future<IndexedChunk> completedTask = completionService.poll(100,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (completedTask == null) {
                    if (summaryFuture.isCompletedExceptionally()) joinIngestion(summaryFuture);
                    continue;
                }
                IndexedChunk result = completedTask.get();
                if (result.order() < 0 || result.order() >= expectedCount || ordered.get(result.order()) != null) {
                    throw new IllegalStateException("Embedding task returned an invalid chunk order");
                }
                ordered.set(result.order(), result.document());
                completed++;
                if (nextTask < expectedCount) submitted.add(completionService.submit(tasks.get(nextTask++)));
            }
            if (ordered.stream().anyMatch(java.util.Objects::isNull)) {
                throw new IllegalStateException("Embedding task did not return every chunk");
            }
            return ordered;
        } catch (InterruptedException exception) {
            cancelEmbeddingTasks(submitted, documentId, ingestionId, "JOIN_INTERRUPTED");
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Chunk embedding collection was interrupted", exception);
        } catch (ExecutionException exception) {
            cancelEmbeddingTasks(submitted, documentId, ingestionId, "CHUNK_FAILED");
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) throw runtimeException;
            throw new CompletionException(cause);
        } catch (RuntimeException exception) {
            cancelEmbeddingTasks(submitted, documentId, ingestionId, "COLLECTION_FAILED");
            throw exception;
        }
    }

    /**
     * Cancels queued work and interrupts running workers on a best-effort basis.
     * A blocking HTTP implementation may not stop immediately after thread interruption.
     */
    private void cancelEmbeddingTasks(List<Future<IndexedChunk>> submitted,
            String documentId, String ingestionId, String reason) {
        int alreadyCompleted = 0;
        int cancellationRequested = 0;
        for (Future<IndexedChunk> future : submitted) {
            if (future.isDone() && !future.isCancelled()) alreadyCompleted++;
            if (!future.isDone() && future.cancel(true)) cancellationRequested++;
        }
        logger.warn("Chunk embedding tasks cancelled after failure: documentId={}, ingestionId={}, reason={}, "
                        + "submittedCount={}, alreadyCompletedCount={}, cancellationRequestedCount={}, "
                        + "runningHttpCancellation=BEST_EFFORT",
                documentId, ingestionId, reason, submitted.size(), alreadyCompleted, cancellationRequested);
    }

    private record IndexedChunk(int order, ElasticsearchChunkDocument document) { }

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

    /** Reserves a stable logical ID before an asynchronous job is enqueued. */
    public String allocateDocumentId(String requestedDocumentId) {
        return resolveDocumentId(requestedDocumentId);
    }

    private String hashUploadedFile(MultipartFile file) {
        try (java.io.InputStream content = file.getInputStream()) {
            return hashService.hashStream(content);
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
