package com.example.raglab.api;

import com.example.raglab.application.DocumentIndexingResult;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.DocumentSummaryRefreshResult;
import com.example.raglab.domain.ChunkingOptions;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Exposes durable document ingestion operations. */
@RestController
@RequestMapping("/api/documents")
public class DocumentIndexController {

    private static final Logger logger = LoggerFactory.getLogger(DocumentIndexController.class);

    private final DocumentIndexingService indexingService;

    public DocumentIndexController(DocumentIndexingService indexingService) {
        this.indexingService = indexingService;
    }

    /** Parses, chunks, and commits a new generation of an uploaded document. */
    @PostMapping(value = "/index", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentIndexingResult> index(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String documentId,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_MAX_CHARACTERS) int maxCharacters,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS) int overlapCharacters) {
        long startedNanos = System.nanoTime();
        String requestId = MDC.get("requestId");
        logger.info("Document upload controller entered: requestId={}, fileSizeBytes={}, contentType={}, "
                        + "requestedDocumentIdPresent={}, chunkSize={}, overlap={}",
                requestId, file.getSize(), file.getContentType(), documentId != null && !documentId.isBlank(),
                maxCharacters, overlapCharacters);
        try {
            DocumentIndexingResult result = indexingService.index(
                    file, documentId, maxCharacters, overlapCharacters);
            logger.info("Document upload controller completed: requestId={}, documentId={}, ingestionId={}, "
                            + "chunkCount={}, elapsedMs={}",
                    requestId, result.documentId(), result.ingestionId(), result.chunkCount(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return ResponseEntity.status(HttpStatus.CREATED).body(result);
        } catch (RuntimeException exception) {
            logger.error("Document upload controller failed: requestId={}, exceptionType={}, elapsedMs={}",
                    requestId, exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            throw exception;
        }
    }

    /** Re-generates only the file-level summary from already indexed original chunks. */
    @PostMapping("/{documentId}/summary/rebuild")
    public DocumentSummaryRefreshResult rebuildSummary(@org.springframework.web.bind.annotation.PathVariable
            String documentId) {
        return indexingService.regenerateSummary(documentId);
    }
}
