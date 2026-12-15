package com.example.raglab.api;

import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentIndexJobService;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.domain.ChunkingOptions;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Starts long-running file indexing and exposes its owner-scoped result. */
@RestController
@RequestMapping("/api/documents")
public class DocumentIndexJobController {
    private final DocumentIndexingService indexing;
    private final DocumentIndexJobService jobs;
    private final KnowledgeBaseService bases;
    private final AccessPolicyService access;

    public DocumentIndexJobController(DocumentIndexingService indexing, DocumentIndexJobService jobs,
            KnowledgeBaseService bases, AccessPolicyService access) {
        this.indexing = indexing;
        this.jobs = jobs;
        this.bases = bases;
        this.access = access;
    }

    @PostMapping(value = "/index/async", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentIndexJobService.JobView> submit(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String documentId,
            @RequestParam(required = false) String knowledgeBaseId,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_MAX_CHARACTERS) int maxCharacters,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS) int overlapCharacters,
            HttpServletRequest request) {
        AuthUser user = actor(request);
        String targetBase = bases.require(knowledgeBaseId);
        String requestedDocumentId = documentId == null || documentId.isBlank() ? null : documentId.trim();
        String effectiveDocumentId = indexing.allocateDocumentId(requestedDocumentId);
        if (requestedDocumentId != null) {
            java.util.Optional<String> currentBase = bases.findDocumentBase(requestedDocumentId);
            if (currentBase.isPresent()) {
                if (knowledgeBaseId == null) targetBase = currentBase.get();
                else if (!currentBase.get().equals(targetBase))
                    throw new IllegalArgumentException("documentId is outside the selected knowledge base");
            }
        }
        access.requireMaintainBase(user.userId(), targetBase);
        DocumentIndexingService.PreparedUpload upload = indexing.prepareUpload(file,
                maxCharacters, overlapCharacters);
        DocumentIndexJobService.JobView job = jobs.submit(upload, effectiveDocumentId, targetBase,
                user.userId(), MDC.get("requestId"));
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(URI.create("/api/documents/index-jobs/" + job.jobId())).body(job);
    }

    @GetMapping("/index-jobs/{jobId}")
    public DocumentIndexJobService.JobView get(@PathVariable String jobId, HttpServletRequest request) {
        AuthUser user = actor(request);
        return jobs.get(jobId, user.userId(), user.isAdmin());
    }

    /** Explicit replacement: the selected logical document must still exist and be maintainable. */
    @PostMapping(value = "/{documentId}/index/async", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentIndexJobService.JobView> replace(
            @PathVariable String documentId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_MAX_CHARACTERS) int maxCharacters,
            @RequestParam(defaultValue = "" + ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS) int overlapCharacters,
            HttpServletRequest request) {
        AuthUser user = actor(request);
        String targetId = indexing.allocateDocumentId(documentId);
        String targetBase = access.requireMaintainDocument(user.userId(), targetId).knowledgeBaseId();
        DocumentIndexingService.PreparedUpload upload = indexing.prepareUpload(file,
                maxCharacters, overlapCharacters);
        DocumentIndexJobService.JobView job = jobs.submitReplacement(upload, targetId, targetBase,
                user.userId(), MDC.get("requestId"));
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(URI.create("/api/documents/index-jobs/" + job.jobId())).body(job);
    }

    private AuthUser actor(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return user;
    }
}
