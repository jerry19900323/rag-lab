package com.example.raglab.api;

import com.example.raglab.application.DocumentQueryService;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.application.IngestionSummary;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes document metadata and ingestion history for management clients. */
@RestController
@RequestMapping("/api/documents")
public class DocumentQueryController {

    private final DocumentQueryService queryService;

    public DocumentQueryController(DocumentQueryService queryService) {
        this.queryService = queryService;
    }

    public PagedResult<DocumentSummary> listDocuments(int page, int size, String document) {
        return queryService.listDocuments(page, size, document);
    }

    public PagedResult<DocumentSummary> listDocuments(int page, int size, String document,
            String knowledgeBaseId) {
        return queryService.listDocuments(page, size, document, knowledgeBaseId);
    }

    public DocumentSummary getDocument(String documentId) { return queryService.getDocument(documentId); }

    public PagedResult<IngestionSummary> listIngestions(String documentId, int page, int size) {
        return queryService.listIngestions(documentId, page, size);
    }

    @GetMapping
    public PagedResult<DocumentSummary> listDocuments(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String document,
            @RequestParam(required = false) String knowledgeBaseId,
            HttpServletRequest request) {
        return queryService.listDocuments(page, size, document, knowledgeBaseId, userId(request));
    }

    @GetMapping("/{documentId}")
    public DocumentSummary getDocument(@PathVariable String documentId, HttpServletRequest request) {
        return queryService.getDocument(documentId, userId(request));
    }

    @GetMapping("/replacement-targets")
    public PagedResult<DocumentSummary> replacementTargets(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String document,
            @RequestParam(required = false) String knowledgeBaseId,
            HttpServletRequest request) {
        return queryService.findReplacementTargets(page, size, document, knowledgeBaseId, userId(request));
    }

    @GetMapping("/{documentId}/ingestions")
    public PagedResult<IngestionSummary> listIngestions(
            @PathVariable String documentId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        return queryService.listIngestions(documentId, page, size, userId(request));
    }

    private long userId(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return user.userId();
    }
}
