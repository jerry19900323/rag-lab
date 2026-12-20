package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.example.raglab.domain.DocumentChunk;
import com.example.raglab.domain.ChunkingOptions;
import com.example.raglab.domain.SourceReference;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkDocument;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import com.example.raglab.infrastructure.document.DocumentParserRouter;
import com.example.raglab.infrastructure.document.TextDocumentParser;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class DocumentIndexingServiceTest {

    private final DocumentProcessingService processingService = mock(DocumentProcessingService.class);
    private final ElasticsearchChunkStore chunkStore = mock(ElasticsearchChunkStore.class);
    private final DocumentIdentifierGenerator identifierGenerator = mock(DocumentIdentifierGenerator.class);
    private final Sha256HashService hashService = new Sha256HashService();
    private final DocumentMetadataStore metadataStore = mock(DocumentMetadataStore.class);
    private final DocumentIndexLock indexLock = mock(DocumentIndexLock.class);
    private final DocumentIndexLock.LockHandle lockHandle = mock(DocumentIndexLock.LockHandle.class);
    private final EmbeddingService embeddingService = mock(EmbeddingService.class);
    private final EmbeddingService.IndexingSession embeddingSession = mock(EmbeddingService.IndexingSession.class);
    private final DocumentSummaryGenerator summaryGenerator = mock(DocumentSummaryGenerator.class);
    private final DocumentIndexingService service = new DocumentIndexingService(
            processingService, chunkStore, identifierGenerator, hashService, metadataStore, indexLock,
            embeddingService, summaryGenerator);

    DocumentIndexingServiceTest() {
        when(indexLock.acquire(anyString())).thenReturn(lockHandle);
        when(embeddingService.openIndexingSession()).thenReturn(embeddingSession);
        when(embeddingSession.configured()).thenReturn(false);
        when(summaryGenerator.generate(any())).thenReturn(
                new SummaryGenerationResult("Brief document description", "GENERATED", "FULL", 1, 1));
    }

    @Test
    void asyncUploadCreatesProcessingRecordBeforeBackgroundIndexing() {
        when(identifierGenerator.newIngestionId()).thenReturn("ing-async");
        DocumentChunk chunk = new DocumentChunk(0, 0, 5, 5, "hello");
        var upload = new DocumentIndexingService.PreparedUpload(
                new DocumentProcessingResult("notes.txt", "TEXT", 5, 1, 800, 100, List.of(chunk)),
                "hash-async", "text/plain");

        DocumentIngestionMetadata reservation = service.beginAsync(upload, "doc-async", "base-1");

        assertThat(reservation.ingestionId()).isEqualTo("ing-async");
        verify(metadataStore).begin(reservation);
        verify(metadataStore, never()).complete(any(), any());

        DocumentIndexingResult result = service.indexPreparedAsync(upload, reservation);

        assertThat(result.ingestionId()).isEqualTo("ing-async");
        verify(metadataStore).begin(reservation);
        verify(metadataStore).complete(any(), any());
    }

    @Test
    void explicitReplacementDoesNotRecreateADeletedDocument() {
        DocumentMetadataQuery query = mock(DocumentMetadataQuery.class);
        DocumentIndexingService replacement = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService,
                summaryGenerator, null, MetadataFieldRegistry.defaults(), query);
        var upload = new DocumentIndexingService.PreparedUpload(
                new DocumentProcessingResult("notes.txt", "TEXT", 5, 0, 800, 100, List.of()),
                "hash", "text/plain");
        when(query.findDocument("deleted")).thenReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> replacement.beginAsync(upload, "deleted", "base-1", true))
                .isInstanceOf(DocumentNotFoundException.class);
        verify(metadataStore, never()).begin(any());
    }

    @Test
    void shouldGenerateIdsHashContentAndStoreProcessedChunks() {
        byte[] bytes = "hello world".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "notes.txt", "text/plain", bytes);
        DocumentChunk chunk = new DocumentChunk(0, 0, 11, 11, "hello world");
        when(identifierGenerator.newDocumentId()).thenReturn("doc-generated");
        when(identifierGenerator.newIngestionId()).thenReturn("batch-generated");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "notes.txt", "TEXT", 11, 1, 800, 100, List.of(chunk)));

        DocumentIndexingResult result = service.index(file, null, 800, 100);

        assertThat(result.documentId()).isEqualTo("doc-generated");
        assertThat(result.ingestionId()).isEqualTo("batch-generated");
        assertThat(result.documentHash()).hasSize(64);
        assertThat(result.chunkCount()).isEqualTo(1);
        assertThat(result.summary()).isEqualTo("Brief document description");
        assertThat(result.summaryStatus()).isEqualTo("GENERATED");
        assertThat(result.summaryCoverage()).isEqualTo("FULL");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> chunksCaptor = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(
                org.mockito.ArgumentMatchers.eq("doc-generated"),
                org.mockito.ArgumentMatchers.eq("batch-generated"),
                chunksCaptor.capture());
        ElasticsearchChunkDocument stored = chunksCaptor.getValue().get(0);
        assertThat(stored.documentHash()).isEqualTo(result.documentHash());
        assertThat(stored.contentHash()).isEqualTo(hashService.hashText("hello world"));
        assertThat(stored.elasticsearchId()).isEqualTo("doc-generated:batch-generated:0");
        assertThat(stored.indexedAt()).isEqualTo(result.indexedAt());
        assertThat(stored.documentSummary()).isNull();
        ElasticsearchChunkDocument profile = chunksCaptor.getValue().get(1);
        assertThat(profile.documentProfile()).isTrue();
        assertThat(profile.documentSummary()).isEqualTo("Brief document description");
        assertThat(profile.systemMetadata()).containsEntry("summary_status", "GENERATED")
                .containsEntry("summary_coverage", "FULL");
        ArgumentCaptor<DocumentIngestionMetadata> metadataCaptor =
                ArgumentCaptor.forClass(DocumentIngestionMetadata.class);
        verify(metadataStore).begin(metadataCaptor.capture());
        verify(metadataStore).complete(
                metadataCaptor.capture(),
                org.mockito.ArgumentMatchers.any(java.time.Instant.class));
        assertThat(metadataCaptor.getAllValues().get(0).documentMetadataJson()).isNull();
        assertThat(metadataCaptor.getAllValues().get(1).systemMetadataJson())
                .contains("\"source_type\":\"UPLOAD\"", "\"document_version\":\"batch-generated\"");
        assertThat(metadataCaptor.getAllValues().get(1).documentSummaryStatus()).isEqualTo("GENERATED");
        assertThat(metadataCaptor.getAllValues().get(1).documentSummaryCoverage()).isEqualTo("FULL");
        verify(lockHandle).close();
    }

    @Test
    void hashesUploadedContentFromStreamWithoutRequestingAFullByteArray() throws Exception {
        byte[] bytes = "streamed upload bytes".getBytes(StandardCharsets.UTF_8);
        MultipartFile file = mock(MultipartFile.class);
        when(file.getName()).thenReturn("file");
        when(file.getOriginalFilename()).thenReturn("streamed.txt");
        when(file.getContentType()).thenReturn("text/plain");
        when(file.getSize()).thenReturn((long) bytes.length);
        when(file.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        when(file.getBytes()).thenThrow(new IOException("full-file read must not be used for hashing"));
        DocumentChunk chunk = new DocumentChunk(0, 0, 21, 21, "streamed upload bytes");
        when(identifierGenerator.newDocumentId()).thenReturn("doc-stream-hash");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-stream-hash");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "streamed.txt", "TEXT", 21, 1, 800, 100, List.of(chunk)));

        DocumentIndexingResult result = service.index(file, null, 800, 100);

        assertThat(result.documentHash()).isEqualTo(hashService.hashBytes(bytes));
        verify(file).getInputStream();
        verify(file, never()).getBytes();
    }

    @Test
    void indexesOneShortChunkWithDefaultChunkingOptionsWithoutExternalModelCalls() {
        String content = "A".repeat(120) + "\n";
        MockMultipartFile file = new MockMultipartFile("file", "short.txt", "text/plain",
                content.getBytes(StandardCharsets.UTF_8));
        DocumentProcessingService realProcessingService = new DocumentProcessingService(
                new DocumentParserRouter(List.of(new TextDocumentParser())), new StableTextChunker());
        DocumentIndexingService realIngestion = new DocumentIndexingService(realProcessingService,
                chunkStore, identifierGenerator, hashService, metadataStore, indexLock,
                embeddingService, summaryGenerator);
        when(identifierGenerator.newDocumentId()).thenReturn("doc-short-defaults");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-short-defaults");

        DocumentIndexingResult result = realIngestion.index(file, null,
                ChunkingOptions.DEFAULT_MAX_CHARACTERS, ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS);

        assertThat(result.chunkCount()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> saved = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-short-defaults"),
                org.mockito.ArgumentMatchers.eq("ing-short-defaults"), saved.capture());
        List<ElasticsearchChunkDocument> contentChunks = saved.getValue().stream()
                .filter(chunk -> !chunk.documentProfile()).toList();
        assertThat(contentChunks).hasSize(1);
        assertThat(contentChunks.get(0).startOffset()).isZero();
        assertThat(contentChunks.get(0).endOffset()).isEqualTo(120);
        assertThat(contentChunks.get(0).content()).isEqualTo("A".repeat(120));
        verify(summaryGenerator).generate(any());
    }

    @Test
    void storesConfiguredEmbeddingWithEachChunk() {
        MockMultipartFile file = new MockMultipartFile("file", "notes.txt", "text/plain",
                "hello".getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-1");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-1");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "notes.txt", "TEXT", 5, 1, 800, 100,
                List.of(new DocumentChunk(0, 0, 5, 5, "hello"))));
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("CLOUDFLARE:account:model");
        when(embeddingSession.embed("hello")).thenReturn(List.of(0.1f, 0.2f));

        service.index(file, null, 800, 100);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> saved = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-1"),
                org.mockito.ArgumentMatchers.eq("ing-1"), saved.capture());
        assertThat(saved.getValue().get(0).embedding()).containsExactly(0.1f, 0.2f);
        assertThat(saved.getValue().get(0).embeddingModelKey()).isEqualTo("CLOUDFLARE:account:model");
    }

    @Test
    void cancelsQueuedAndInterruptsRunningEmbeddingTasksAfterFirstChunkFailure() throws Exception {
        String source = "chunk-0 chunk-1 chunk-2 chunk-3";
        List<DocumentChunk> chunks = List.of(
                new DocumentChunk(0, 0, 7, 7, "chunk-0"),
                new DocumentChunk(1, 8, 15, 7, "chunk-1"),
                new DocumentChunk(2, 16, 23, 7, "chunk-2"),
                new DocumentChunk(3, 24, 31, 7, "chunk-3"));
        MockMultipartFile file = new MockMultipartFile("file", "chunks.txt", "text/plain",
                source.getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-embedding-cancel");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-embedding-cancel");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "chunks.txt", "TEXT", source.length(), chunks.size(), 800, 100, chunks));
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("OPENAI:test");
        CountDownLatch twoOtherWorkersStarted = new CountDownLatch(2);
        CountDownLatch runningWorkersInterrupted = new CountDownLatch(2);
        doAnswer(invocation -> {
            String text = invocation.getArgument(0);
            if ("chunk-0".equals(text)) {
                assertThat(twoOtherWorkersStarted.await(3, TimeUnit.SECONDS)).isTrue();
                throw new EmbeddingException("simulated temporary failure");
            }
            if ("chunk-1".equals(text) || "chunk-2".equals(text)) {
                twoOtherWorkersStarted.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException exception) {
                    runningWorkersInterrupted.countDown();
                    Thread.currentThread().interrupt();
                    throw new EmbeddingException("simulated cancellation", exception);
                }
            }
            return List.of(0.1f, 0.2f);
        }).when(embeddingSession).embed(anyString());

        assertThatThrownBy(() -> service.index(file, null, 800, 100))
                .isInstanceOf(EmbeddingException.class)
                .hasMessage("simulated temporary failure");

        assertThat(runningWorkersInterrupted.await(3, TimeUnit.SECONDS)).isTrue();
        verify(embeddingSession, never()).embed("chunk-3");
        verify(chunkStore, never()).replaceDocumentChunks(anyString(), anyString(), anyList());
        verify(metadataStore).fail(any(), any(java.time.Instant.class), anyString());
    }

    @Test
    void storesEmbeddingResultsInOriginalChunkOrderWhenWorkersFinishOutOfOrder() throws Exception {
        String source = "first second";
        List<DocumentChunk> chunks = List.of(
                new DocumentChunk(0, 0, 5, 5, "first"),
                new DocumentChunk(1, 6, 12, 6, "second"));
        MockMultipartFile file = new MockMultipartFile("file", "ordered.txt", "text/plain",
                source.getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-embedding-order");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-embedding-order");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "ordered.txt", "TEXT", source.length(), chunks.size(), 800, 100, chunks));
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("OPENAI:test");
        CountDownLatch secondChunkCompleted = new CountDownLatch(1);
        doAnswer(invocation -> {
            String text = invocation.getArgument(0);
            if ("first".equals(text)) {
                assertThat(secondChunkCompleted.await(3, TimeUnit.SECONDS)).isTrue();
                return List.of(0.0f);
            }
            secondChunkCompleted.countDown();
            return List.of(1.0f);
        }).when(embeddingSession).embed(anyString());

        service.index(file, null, 800, 100);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> saved = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-embedding-order"),
                org.mockito.ArgumentMatchers.eq("ing-embedding-order"), saved.capture());
        assertThat(saved.getValue().get(0).chunkIndex()).isZero();
        assertThat(saved.getValue().get(0).embedding()).containsExactly(0.0f);
        assertThat(saved.getValue().get(1).chunkIndex()).isEqualTo(1);
        assertThat(saved.getValue().get(1).embedding()).containsExactly(1.0f);
    }

    @Test
    void correlatesConcurrentAnalysisTasksAndDoesNotLogDocumentOrMetadataValues(CapturedOutput output)
            throws Exception {
        String sourceSentinel = "PRIVATE_DOCUMENT_SENTINEL_71A";
        String summarySentinel = "PRIVATE_SUMMARY_SENTINEL_82B";
        MockMultipartFile file = new MockMultipartFile("file", "safe.txt", "text/plain",
                sourceSentinel.getBytes(StandardCharsets.UTF_8));
        DocumentProcessingResult processed = new DocumentProcessingResult("safe.txt", "TEXT",
                sourceSentinel.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, sourceSentinel.length(), sourceSentinel.length(), sourceSentinel)));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-timing");
        when(identifierGenerator.newIngestionId()).thenReturn("analysis-timing");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);

        CountDownLatch bothTasksStarted = new CountDownLatch(2);
        DocumentMetadataExtractor metadataExtractor = mock(DocumentMetadataExtractor.class);
        when(metadataExtractor.extract(any())).thenAnswer(invocation -> {
            bothTasksStarted.countDown();
            if (!bothTasksStarted.await(3, TimeUnit.SECONDS))
                throw new AssertionError("Metadata and summary tasks did not overlap");
            return DocumentMetadata.empty();
        });
        when(summaryGenerator.generate(any())).thenAnswer(invocation -> {
            bothTasksStarted.countDown();
            if (!bothTasksStarted.await(3, TimeUnit.SECONDS))
                throw new AssertionError("Metadata and summary tasks did not overlap");
            return new SummaryGenerationResult(summarySentinel, "GENERATED", "FULL", 1, 1);
        });
        DocumentIndexingService concurrentService = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService, summaryGenerator,
                metadataExtractor, MetadataFieldRegistry.defaults());

        concurrentService.index(file, null, 800, 100);

        assertThat(output.getAll())
                .contains("analysisId=analysis-timing, task=METADATA", "analysisId=analysis-timing, task=SUMMARY",
                        "taskMs=", "elapsedFromAnalysisMs=", "metadataMs=", "summaryMs=", "wallMs=")
                .doesNotContain(sourceSentinel, summarySentinel);
    }

    @Test
    void startsChunkEmbeddingAfterMetadataWhileSummaryIsStillRunning() throws Exception {
        String content = "A chunk whose embedding can overlap summary generation";
        MockMultipartFile file = new MockMultipartFile("file", "overlap.txt", "text/plain",
                content.getBytes(StandardCharsets.UTF_8));
        DocumentProcessingResult processed = new DocumentProcessingResult("overlap.txt", "TEXT",
                content.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, content.length(), content.length(), content)));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-analysis-overlap");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-analysis-overlap");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);
        CountDownLatch summaryStarted = new CountDownLatch(1);
        CountDownLatch allowSummaryToFinish = new CountDownLatch(1);
        when(summaryGenerator.generate(any())).thenAnswer(invocation -> {
            summaryStarted.countDown();
            if (!allowSummaryToFinish.await(3, TimeUnit.SECONDS))
                throw new AssertionError("Test did not release summary generation");
            return new SummaryGenerationResult("Summary ready", "GENERATED", "FULL", 1, 1);
        });
        CountDownLatch embeddingStarted = new CountDownLatch(1);
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("test-model");
        when(embeddingSession.embed(anyString())).thenAnswer(invocation -> {
            embeddingStarted.countDown();
            return List.of(0.1f, 0.2f);
        });
        java.util.concurrent.CompletableFuture<DocumentIndexingResult> upload =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.index(file, null, 800, 100));

        assertThat(summaryStarted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(embeddingStarted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(upload.isDone()).isFalse();
        allowSummaryToFinish.countDown();
        assertThat(upload.get(3, TimeUnit.SECONDS).summary()).isEqualTo("Summary ready");
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-analysis-overlap"),
                org.mockito.ArgumentMatchers.eq("ing-analysis-overlap"), anyList());
    }

    @Test
    void exposesExistingDatabaseCompletionFailureAfterEsGenerationReplacement() {
        String content = "generation content";
        MockMultipartFile file = new MockMultipartFile("file", "generation.txt", "text/plain",
                content.getBytes(StandardCharsets.UTF_8));
        DocumentProcessingResult processed = new DocumentProcessingResult("generation.txt", "TEXT",
                content.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, content.length(), content.length(), content)));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-complete-failure-window");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-complete-failure-window");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);
        org.mockito.Mockito.doThrow(new IllegalStateException("simulated MySQL completion failure"))
                .when(metadataStore).complete(any(), any(java.time.Instant.class));

        assertThatThrownBy(() -> service.index(file, null, 800, 100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated MySQL completion failure");

        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-complete-failure-window"),
                org.mockito.ArgumentMatchers.eq("ing-complete-failure-window"), anyList());
        verify(metadataStore, never()).fail(any(), any(java.time.Instant.class), anyString());
    }

    @Test
    void storesSummaryAndMetadataFromAnswerModelFallbackWhenSpecializedModelsAreAbsent() {
        String source = "Payment Processing Guide. The system retries failed requests up to three times.";
        DocumentProcessingResult processed = new DocumentProcessingResult("payments.txt", "TEXT",
                source.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, source.length(), source.length(), source)));
        MockMultipartFile file = new MockMultipartFile("file", "payments.txt", "text/plain",
                source.getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-fallback-model");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-fallback-model");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);

        ModelSelectionResolver models = mock(ModelSelectionResolver.class);
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER,
                ModelProvider.CLOUDFLARE, "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        ChatCompletionClient completion = mock(ChatCompletionClient.class);
        when(completion.summarizeDocumentWithStatus(org.mockito.ArgumentMatchers.eq(answerModel),
                anyString(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(new ChatCompletionClient.SummaryText(
                        "Payment Processing Guide describes retries for failed requests.", false));
        when(completion.extractDocumentMetadata(org.mockito.ArgumentMatchers.eq(answerModel), anyString()))
                .thenReturn(Map.of("title", "Payment Processing Guide", "title_source", "ORIGINAL",
                        "document_type", "TECHNICAL_DOCUMENT", "topics", List.of("failed requests"),
                        "keywords", List.of("retries", "three times"), "entities", List.of(),
                        "document_subject", List.of()));
        DocumentSummaryGenerator summaries = new DocumentSummaryGenerator(models, completion);
        DocumentMetadataExtractor extractor = new DocumentMetadataExtractor(models, completion);
        DocumentIndexingService ingestion = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService, summaries,
                extractor, MetadataFieldRegistry.defaults());

        DocumentIndexingResult indexed = ingestion.index(file, null, 800, 100);

        assertThat(indexed.summary()).contains("Payment Processing Guide", "failed requests");
        assertThat(indexed.summaryStatus()).isEqualTo("GENERATED");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> chunks = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-fallback-model"),
                org.mockito.ArgumentMatchers.eq("ing-fallback-model"), chunks.capture());
        ElasticsearchChunkDocument profile = chunks.getValue().stream()
                .filter(ElasticsearchChunkDocument::documentProfile).findFirst().orElseThrow();
        assertThat(profile.documentSummary()).contains("Payment Processing Guide", "failed requests");
        assertThat(profile.documentMetadata()).containsEntry("title", "Payment Processing Guide")
                .containsEntry("document_type", "TECHNICAL_DOCUMENT")
                .containsEntry("topics", List.of("failed requests"));
        ArgumentCaptor<DocumentIngestionMetadata> stored = ArgumentCaptor.forClass(DocumentIngestionMetadata.class);
        verify(metadataStore).begin(stored.capture());
        assertThat(stored.getValue().documentSummary()).isNull();
        assertThat(stored.getValue().documentMetadataJson()).contains("\"title\":\"Payment Processing Guide\"");
        ArgumentCaptor<DocumentIngestionMetadata> completed = ArgumentCaptor.forClass(DocumentIngestionMetadata.class);
        verify(metadataStore).complete(completed.capture(), any(java.time.Instant.class));
        assertThat(completed.getValue().documentSummary()).contains("Payment Processing Guide");
    }

    @Test
    void uploadsThroughNormalIngestionAndPersistsMetadataFromFallbackModelAfterOneFormatRetry() {
        String source = "李二龙的工作经历。李二龙具有Java开发经验，负责支付系统，并进行了数据库性能优化。";
        DocumentProcessingResult processed = new DocumentProcessingResult("resume.txt", "TEXT",
                source.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, source.length(), source.length(), source)));
        MockMultipartFile file = new MockMultipartFile("file", "resume.txt", "text/plain",
                source.getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-metadata-retry");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-metadata-retry");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);

        ResolvedModel fallbackModel = new ResolvedModel(ModelPurpose.DOCUMENT_SUMMARY,
                ModelProvider.CLOUDFLARE, "@cf/zai-org/glm-4.7-flash", "secret", "account-123",
                "https://api.cloudflare.com/client/v4/accounts/account-123/ai/v1");
        ModelSelectionResolver models = mock(ModelSelectionResolver.class);
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(fallbackModel));
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        String endpoint = "https://api.cloudflare.com/client/v4/accounts/account-123/ai/v1/chat/completions";
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(endpoint))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        modelResponse("{\"title\":\"李二龙的工作经历\""), MediaType.APPLICATION_JSON));
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(endpoint))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        modelResponse("{\"title\":\"李二龙的工作经历\",\"title_source\":\"GENERATED\","
                                + "\"document_type\":\"RESUME\",\"topics\":[\"Java开发\",\"数据库优化\"],"
                                + "\"keywords\":[\"Java\",\"支付系统\"],\"entities\":[{\"name\":\"李二龙\","
                                + "\"type\":\"PERSON\"}],\"document_subject\":\"李二龙\","
                                + "\"applicability\":[\"invalid\"]}"), MediaType.APPLICATION_JSON));

        ChatCompletionClient completion = new ChatCompletionClient(clientBuilder.build());
        DocumentMetadataExtractor extractor = new DocumentMetadataExtractor(models, completion);
        DocumentIndexingService ingestion = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService,
                summaryGenerator, extractor, MetadataFieldRegistry.defaults());

        DocumentIndexingResult indexed = ingestion.index(file, null, 800, 100);

        assertThat(indexed.documentId()).isEqualTo("doc-metadata-retry");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> chunks = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-metadata-retry"),
                org.mockito.ArgumentMatchers.eq("ing-metadata-retry"), chunks.capture());
        ElasticsearchChunkDocument profile = chunks.getValue().stream()
                .filter(ElasticsearchChunkDocument::documentProfile).findFirst().orElseThrow();
        assertThat(profile.documentMetadata()).containsEntry("title", "李二龙的工作经历")
                .containsEntry("topics", List.of("Java开发", "数据库优化"))
                .containsEntry("document_subject", List.of("李二龙"));
        assertThat(profile.metadataFilter()).containsEntry("entity_names", List.of("李二龙"));
        ArgumentCaptor<DocumentIngestionMetadata> stored = ArgumentCaptor.forClass(DocumentIngestionMetadata.class);
        verify(metadataStore).complete(stored.capture(), any(java.time.Instant.class));
        assertThat(stored.getValue().documentMetadataJson()).contains("李二龙", "Java开发", "数据库优化");
        assertThat(stored.getValue().documentSummary()).isEqualTo("Brief document description");
        server.verify();
    }

    @Test
    void persistsExplicitCrossChunkRoleEvidenceAndSubject() {
        String uploadedText = "Cinder Relay serves as the Reliability Coordinator for the monitoring workflow.";
        MockMultipartFile file = new MockMultipartFile("file", "operations.txt", "text/plain",
                uploadedText.getBytes(StandardCharsets.UTF_8));
        int split = ("Cinder Relay serves as the ").length();
        DocumentProcessingResult processed = new DocumentProcessingResult("operations.txt", "TEXT",
                uploadedText.length(), 2, 800, 100, List.of(
                        new DocumentChunk(0, 0, split, split, uploadedText.substring(0, split)),
                        new DocumentChunk(1, split, uploadedText.length(), uploadedText.length() - split,
                                uploadedText.substring(split))));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-split-role");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-split-role");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);

        ResolvedModel metadataModel = new ResolvedModel(ModelPurpose.DOCUMENT_SUMMARY,
                ModelProvider.CLOUDFLARE, "summary-model", "secret", "account", null);
        ModelSelectionResolver models = mock(ModelSelectionResolver.class);
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(metadataModel));
        ChatCompletionClient completion = mock(ChatCompletionClient.class);
        when(completion.extractDocumentMetadata(org.mockito.ArgumentMatchers.eq(metadataModel), anyString()))
                .thenReturn(Map.of("title", "Operations note", "title_source", "ORIGINAL",
                        "document_type", "TECHNICAL_DOCUMENT",
                        "entities", List.of(Map.of("name", "Cinder Relay", "type", "SYSTEM",
                                "role", "Reliability Coordinator")),
                        "document_subject", List.of("Cinder Relay")));
        DocumentMetadataExtractor extractor = new DocumentMetadataExtractor(models, completion);
        DocumentIndexingService ingestion = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService,
                summaryGenerator, extractor, MetadataFieldRegistry.defaults());

        ingestion.index(file, null, 800, 100);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> chunks = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-split-role"),
                org.mockito.ArgumentMatchers.eq("ing-split-role"), chunks.capture());
        ElasticsearchChunkDocument profile = chunks.getValue().stream()
                .filter(ElasticsearchChunkDocument::documentProfile).findFirst().orElseThrow();
        assertThat(profile.documentMetadata()).containsEntry("document_subject", List.of("Cinder Relay"));
        assertThat(profile.documentMetadata().get("entities")).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> persistedEntity = (Map<String, Object>)
                ((List<?>) profile.documentMetadata().get("entities")).get(0);
        assertThat(persistedEntity).containsEntry("name", "Cinder Relay")
                .containsEntry("role", "Reliability Coordinator")
                .containsEntry("evidence", "Cinder Relay serves as the Reliability Coordinator");

        ArgumentCaptor<DocumentIngestionMetadata> stored = ArgumentCaptor.forClass(DocumentIngestionMetadata.class);
        verify(metadataStore).complete(stored.capture(), any(java.time.Instant.class));
        assertThat(stored.getValue().documentMetadataJson())
                .contains("\"document_subject\":[\"Cinder Relay\"]", "\"name\":\"Cinder Relay\"",
                        "\"role\":\"Reliability Coordinator\"",
                        "Cinder Relay serves as the Reliability Coordinator");
    }

    private String modelResponse(String content) {
        return new JsonMapper().writeValueAsString(Map.of("choices", List.of(Map.of(
                "message", Map.of("content", content), "finish_reason", "stop",
                "usage", Map.of("completion_tokens", 1346)))));
    }

    @Test
    void embedsContextualRetrievalTextAndPreservesOriginalChunkText() {
        MockMultipartFile file = new MockMultipartFile("file", "payments.txt", "text/plain",
                "Retries failed payment requests.".getBytes(StandardCharsets.UTF_8));
        String original = "Retries failed payment requests.";
        DocumentChunk chunk = new DocumentChunk(0, 0, original.length(), original.length(), original,
                List.of(new SourceReference(null, null, null, "Retry policy", "paragraph")));
        DocumentProcessingResult processed = new DocumentProcessingResult(
                "payments.txt", "TEXT", original.length(), 1, 800, 100, List.of(chunk));
        DocumentMetadata metadata = new DocumentMetadata("Payment Service guide", "ORIGINAL",
                "TECHNICAL_DOCUMENT", List.of("en"), List.of("payment retries"), List.of(), List.of(),
                List.of("Payment Service"), List.of(), List.of(), List.of(), java.util.Map.of(), "COMPLETE");
        DocumentMetadataExtractor extractor = mock(DocumentMetadataExtractor.class);
        when(extractor.extract(processed)).thenReturn(metadata);
        when(identifierGenerator.newDocumentId()).thenReturn("doc-context");
        when(identifierGenerator.newIngestionId()).thenReturn("ing-context");
        when(processingService.preview(file, 800, 100)).thenReturn(processed);
        when(summaryGenerator.generate(processed)).thenReturn(
                new SummaryGenerationResult("Payment retries guide", "GENERATED", "FULL", 1, 1));
        String expectedRetrievalText = "文档标题：Payment Service guide；文档主体：Payment Service；章节：Retry policy"
                + "\n正文：" + original;
        when(embeddingSession.configured()).thenReturn(true);
        when(embeddingSession.modelKey()).thenReturn("embedding-model");
        when(embeddingSession.embed(expectedRetrievalText)).thenReturn(List.of(0.4f));
        DocumentIndexingService contextualService = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService,
                summaryGenerator, extractor, MetadataFieldRegistry.defaults());

        contextualService.index(file, null, 800, 100);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ElasticsearchChunkDocument>> saved = ArgumentCaptor.forClass(List.class);
        verify(chunkStore).replaceDocumentChunks(org.mockito.ArgumentMatchers.eq("doc-context"),
                org.mockito.ArgumentMatchers.eq("ing-context"), saved.capture());
        ElasticsearchChunkDocument indexedChunk = saved.getValue().get(0);
        assertThat(indexedChunk.content()).isEqualTo(original);
        assertThat(indexedChunk.retrievalText()).isEqualTo(expectedRetrievalText);
        assertThat(indexedChunk.chunkMetadata()).containsEntry("contextPrefix",
                "文档标题：Payment Service guide；文档主体：Payment Service；章节：Retry policy");
        assertThat(indexedChunk.systemMetadata()).containsEntry("source_type", "UPLOAD")
                .containsEntry("mime_type", "text/plain");
    }

    @Test
    void shouldPreserveCallerDocumentIdWhenReplacingDocument() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "content".getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newIngestionId()).thenReturn("batch-generated");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "notes.txt", "TEXT", 7, 1, 800, 100,
                List.of(new DocumentChunk(0, 0, 7, 7, "content"))));

        DocumentIndexingResult result = service.index(file, "  existing-doc  ", 800, 100);

        assertThat(result.documentId()).isEqualTo("existing-doc");
        verify(chunkStore).replaceDocumentChunks(
                org.mockito.ArgumentMatchers.eq("existing-doc"),
                org.mockito.ArgumentMatchers.eq("batch-generated"),
                anyList());
    }

    @Test
    void shouldRecordFailedIngestionAndReleaseLockWhenElasticsearchFails() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "content".getBytes(StandardCharsets.UTF_8));
        when(identifierGenerator.newDocumentId()).thenReturn("doc-generated");
        when(identifierGenerator.newIngestionId()).thenReturn("batch-generated");
        when(processingService.preview(file, 800, 100)).thenReturn(new DocumentProcessingResult(
                "notes.txt", "TEXT", 7, 1, 800, 100,
                List.of(new DocumentChunk(0, 0, 7, 7, "content"))));
        org.mockito.Mockito.doThrow(new IllegalStateException("bulk failed"))
                .when(chunkStore).replaceDocumentChunks(
                        org.mockito.ArgumentMatchers.eq("doc-generated"),
                        org.mockito.ArgumentMatchers.eq("batch-generated"),
                        anyList());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.index(file, null, 800, 100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("bulk failed");

        verify(metadataStore).fail(
                org.mockito.ArgumentMatchers.any(DocumentIngestionMetadata.class),
                org.mockito.ArgumentMatchers.any(java.time.Instant.class),
                org.mockito.ArgumentMatchers.eq("bulk failed"));
        verify(metadataStore, never()).complete(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(lockHandle).close();
    }

    @Test
    void regeneratesOnlyProfileSummaryWithoutEmbeddingChunksAgain() {
        DocumentMetadataQuery query = mock(DocumentMetadataQuery.class);
        when(query.findDocument("doc-existing")).thenReturn(java.util.Optional.of(new DocumentSummary(
                "doc-existing", "notes.txt", "TEXT", "hash", 5, 1, "ing-current", "COMPLETED",
                java.time.Instant.now(), java.time.Instant.now(), "Old summary")));
        ElasticsearchChunkDocument profile = new ElasticsearchChunkDocument("doc-existing", "ing-current",
                "notes.txt", "TEXT", "hash", -1, "", 0, 0, 0, List.of(), "old", java.time.Instant.now(),
                ElasticsearchChunkDocument.SCHEMA_VERSION, null, null, "Old summary", true,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(),
                "Old summary", java.util.Map.of("document_version", "ing-current"), null);
        ElasticsearchChunkDocument chunk = new ElasticsearchChunkDocument("doc-existing", "ing-current",
                "notes.txt", "TEXT", "hash", 0, "source text", 11, 0, 11, List.of(), "hash",
                java.time.Instant.now(), ElasticsearchChunkDocument.SCHEMA_VERSION);
        when(chunkStore.loadDocumentGeneration("doc-existing", "ing-current"))
                .thenReturn(List.of(profile, chunk));
        when(summaryGenerator.generate(any())).thenReturn(
                new SummaryGenerationResult("New summary from source text", "GENERATED", "FULL", 1, 1));
        when(metadataStore.updateSummary(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(true);
        DocumentIndexingService refreshService = new DocumentIndexingService(processingService, chunkStore,
                identifierGenerator, hashService, metadataStore, indexLock, embeddingService, summaryGenerator,
                null, MetadataFieldRegistry.defaults(), query);

        DocumentSummaryRefreshResult result = refreshService.regenerateSummary("doc-existing");

        assertThat(result.summary()).isEqualTo("New summary from source text");
        assertThat(result.documentVersion()).isEqualTo("ing-current");
        verify(chunkStore).replaceDocumentProfile(org.mockito.ArgumentMatchers.argThat(updated ->
                updated.documentProfile() && updated.documentSummary().equals("New summary from source text")
                        && updated.ingestionId().equals("ing-current")));
        verify(metadataStore).updateSummary(org.mockito.ArgumentMatchers.eq("doc-existing"),
                org.mockito.ArgumentMatchers.eq("ing-current"),
                org.mockito.ArgumentMatchers.eq("New summary from source text"),
                org.mockito.ArgumentMatchers.eq("GENERATED"), org.mockito.ArgumentMatchers.eq("FULL"), any());
        verify(embeddingSession, never()).embed(anyString());
    }
}
