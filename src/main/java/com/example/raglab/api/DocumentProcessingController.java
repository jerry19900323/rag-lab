package com.example.raglab.api;

import com.example.raglab.application.DocumentProcessingResult;
import com.example.raglab.application.DocumentProcessingService;
import com.example.raglab.domain.ChunkingOptions;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Exposes document parsing and chunk-preview operations. */
@RestController
@RequestMapping("/api/documents")
public class DocumentProcessingController {

    private static final Logger logger = LoggerFactory.getLogger(DocumentProcessingController.class);

    private final DocumentProcessingService service;

    public DocumentProcessingController(DocumentProcessingService service) {
        this.service = service;
    }

    /** Parses and chunks a supported text, PDF, or Word upload for immediate inspection. */
    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DocumentProcessingResult preview(
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_MAX_CHARACTERS) int maxCharacters,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS) int overlapCharacters) {
        long startedNanos = System.nanoTime();
        String requestId = MDC.get("requestId");
        logger.info("Document preview controller entered: requestId={}, fileSizeBytes={}, contentType={}, "
                        + "chunkSize={}, overlap={}",
                requestId, file.getSize(), file.getContentType(), maxCharacters, overlapCharacters);
        try {
            DocumentProcessingResult result = service.preview(file, maxCharacters, overlapCharacters);
            logger.info("Document preview completed: requestId={}, documentType={}, characterCount={}, "
                            + "chunkCount={}, elapsedMs={}",
                    requestId, result.documentType(), result.characterCount(), result.chunkCount(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return result;
        } catch (RuntimeException exception) {
            logger.error("Document preview failed: requestId={}, exceptionType={}, elapsedMs={}", requestId,
                    exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            throw exception;
        }
    }
}
