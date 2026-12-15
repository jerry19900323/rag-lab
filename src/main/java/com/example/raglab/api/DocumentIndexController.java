package com.example.raglab.api;

import com.example.raglab.application.DocumentIndexingResult;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.DocumentSummaryRefreshResult;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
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
    private final KnowledgeBaseService knowledgeBases;
    private final AccessPolicyService access;

    public DocumentIndexController(DocumentIndexingService indexingService) {
        this.indexingService = indexingService;
        this.knowledgeBases = null;
        this.access = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentIndexController(DocumentIndexingService indexingService,
            org.springframework.beans.factory.ObjectProvider<KnowledgeBaseService> knowledgeBases,
            org.springframework.beans.factory.ObjectProvider<AccessPolicyService> access) {
        this.indexingService = indexingService;
        this.knowledgeBases = knowledgeBases.getIfAvailable();
        this.access = access.getIfAvailable();
    }

    /** Parses, chunks, and commits a new generation of an uploaded document. */
    public ResponseEntity<DocumentIndexingResult> index(MultipartFile file, String documentId,
            int maxCharacters, int overlapCharacters) {
        return index(file, documentId, null, maxCharacters, overlapCharacters);
    }

    public ResponseEntity<DocumentIndexingResult> index(MultipartFile file, String documentId,
            String knowledgeBaseId, int maxCharacters, int overlapCharacters) {
        return index(file, documentId, knowledgeBaseId, maxCharacters, overlapCharacters, null);
    }

    @PostMapping(value = "/index", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentIndexingResult> index(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String documentId,
            @RequestParam(required = false) String knowledgeBaseId,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_MAX_CHARACTERS) int maxCharacters,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS) int overlapCharacters,
            HttpServletRequest request) {
        long startedNanos = System.nanoTime();
        String requestId = MDC.get("requestId");
        logger.info("Document upload controller entered: requestId={}, fileSizeBytes={}, contentType={}, "
                        + "requestedDocumentIdPresent={}, chunkSize={}, overlap={}",
                requestId, file.getSize(), file.getContentType(), documentId != null && !documentId.isBlank(),
                maxCharacters, overlapCharacters);
        try {
            String effectiveBase = knowledgeBases == null ? knowledgeBaseId : knowledgeBases.require(knowledgeBaseId);
            if (knowledgeBases != null && documentId != null && !documentId.isBlank()) {
                java.util.Optional<String> currentBase = knowledgeBases.findDocumentBase(documentId);
                if (currentBase.isPresent()) {
                    if (knowledgeBaseId == null) effectiveBase = currentBase.get();
                    else if (!currentBase.get().equals(effectiveBase))
                        throw new IllegalArgumentException("documentId is outside the selected knowledge base");
                }
            }
            if (access != null) {
                AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
                if (user == null) throw new IllegalStateException("Authenticated user is required");
                access.requireMaintainBase(user.userId(), effectiveBase);
            }
            DocumentIndexingResult result = knowledgeBases == null
                    ? indexingService.index(file, documentId, maxCharacters, overlapCharacters)
                    : indexingService.index(file, documentId, maxCharacters, overlapCharacters, effectiveBase);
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
            String documentId, HttpServletRequest request) {
        if (access != null) {
            AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
            if (user == null) throw new IllegalStateException("Authenticated user is required");
            access.requireMaintainDocument(user.userId(), documentId);
        }
        return indexingService.regenerateSummary(documentId);
    }

    public DocumentSummaryRefreshResult rebuildSummary(String documentId) {
        return indexingService.regenerateSummary(documentId);
    }
}
