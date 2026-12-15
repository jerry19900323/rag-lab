package com.example.raglab.api;

import com.example.raglab.application.WebPageImportRequest;
import com.example.raglab.application.WebPageImportService;
import com.example.raglab.application.WebPageIndexingResult;
import com.example.raglab.application.WebPagePreviewResult;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Exposes safe public web-page preview and indexing operations. */
@RestController
@RequestMapping("/api/web-pages")
public class WebPageImportController {

    private final WebPageImportService service;
    private final KnowledgeBaseService bases;
    private final AccessPolicyService access;

    public WebPageImportController(WebPageImportService service) {
        this.service = service;
        this.bases = null;
        this.access = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WebPageImportController(WebPageImportService service,
            org.springframework.beans.factory.ObjectProvider<KnowledgeBaseService> bases,
            org.springframework.beans.factory.ObjectProvider<AccessPolicyService> access) {
        this.service = service;
        this.bases = bases.getIfAvailable();
        this.access = access.getIfAvailable();
    }

    @PostMapping("/preview")
    public WebPagePreviewResult preview(@Valid @RequestBody WebPageImportRequest request) {
        return service.preview(request);
    }

    @PostMapping("/index")
    @ResponseStatus(HttpStatus.CREATED)
    public WebPageIndexingResult index(@Valid @RequestBody WebPageImportRequest request,
            HttpServletRequest httpRequest) {
        if (access == null) return service.index(request);
        String baseId = bases.require(request.knowledgeBaseId());
        if (request.documentId() != null) {
            var currentBase = bases.findDocumentBase(request.documentId());
            if (currentBase.isPresent()) {
                if (request.knowledgeBaseId() == null) baseId = currentBase.get();
                else if (!baseId.equals(currentBase.get()))
                    throw new IllegalArgumentException("documentId is outside the selected knowledge base");
            }
        }
        AuthUser user = (AuthUser) httpRequest.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        access.requireMaintainBase(user.userId(), baseId);
        return service.index(request, baseId);
    }

    public WebPageIndexingResult index(WebPageImportRequest request) { return service.index(request); }
}
