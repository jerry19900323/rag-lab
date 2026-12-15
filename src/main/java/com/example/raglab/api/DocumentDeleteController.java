package com.example.raglab.api;

import com.example.raglab.application.AdminRequiredException;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentDeletionService;
import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Administrator deletion of indexed documents. */
@RestController
@RequestMapping("/api/documents")
public class DocumentDeleteController {

    private final DocumentDeletionService service;
    private final AccessPolicyService access;

    public DocumentDeleteController(DocumentDeletionService service) {
        this.service = service;
        this.access = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentDeleteController(DocumentDeletionService service,
            org.springframework.beans.factory.ObjectProvider<AccessPolicyService> access) {
        this.service = service;
        this.access = access.getIfAvailable();
    }

    @DeleteMapping("/{documentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(HttpServletRequest request, @PathVariable String documentId) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) {
            throw new AdminRequiredException();
        }
        if (access != null) access.requireMaintainDocument(user.userId(), documentId);
        else if (!user.isAdmin()) throw new AdminRequiredException();
        service.delete(documentId);
    }
}
