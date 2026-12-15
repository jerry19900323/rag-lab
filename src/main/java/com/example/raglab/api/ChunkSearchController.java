package com.example.raglab.api;

import com.example.raglab.application.ChunkSearchHit;
import com.example.raglab.application.ChunkSearchRequest;
import com.example.raglab.application.ChunkSearchService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.DocumentScopeService;
import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.util.MultiValueMap;

/** Exposes ranked chunk retrieval to authenticated clients. */
@RestController
@RequestMapping("/api/search")
public class ChunkSearchController {

    private final ChunkSearchService service;
    private final DocumentScopeService scopes;
    private final AccessPolicyService access;
    private final DocumentMetadataQuery documents;

    public ChunkSearchController(ChunkSearchService service) {
        this.service = service;
        this.scopes = null;
        this.access = null;
        this.documents = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ChunkSearchController(ChunkSearchService service,
            org.springframework.beans.factory.ObjectProvider<DocumentScopeService> scopes,
            org.springframework.beans.factory.ObjectProvider<AccessPolicyService> access,
            org.springframework.beans.factory.ObjectProvider<DocumentMetadataQuery> documents) {
        this.service = service;
        this.scopes = scopes.getIfAvailable();
        this.access = access.getIfAvailable();
        this.documents = documents.getIfAvailable();
    }

    @GetMapping
    public PagedResult<ChunkSearchHit> search(
            @RequestParam String query,
            @RequestParam(required = false) String documentId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam MultiValueMap<String, String> parameters, HttpServletRequest request) {
        java.util.Map<String, String> filters = new java.util.LinkedHashMap<>();
        parameters.forEach((key, values) -> {
            if (key.startsWith("filter.") && !key.substring("filter.".length()).isBlank()
                    && values != null && !values.isEmpty())
                filters.put(key.substring("filter.".length()), values.get(0));
        });
        if (scopes == null) return service.search(new ChunkSearchRequest(query, documentId, page, size, filters));
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        java.util.List<String> allowed = scopes.resolve(user.userId(), null, documentId, null);
        String version = documentId == null ? null
                : access.requireReadDocument(user.userId(), documentId).currentIngestionId();
        java.util.Map<String, String> versions = new java.util.LinkedHashMap<>();
        for (String id : allowed) documents.findDocument(id).ifPresent(summary -> {
            if (summary.currentIngestionId() != null)
                versions.put(id, summary.currentIngestionId());
        });
        return service.search(new ChunkSearchRequest(query, documentId, version, page, size,
                filters, allowed, versions));
    }

    public PagedResult<ChunkSearchHit> search(String query, String documentId, int page, int size,
            MultiValueMap<String, String> parameters) {
        return search(query, documentId, page, size, parameters, null);
    }
}
