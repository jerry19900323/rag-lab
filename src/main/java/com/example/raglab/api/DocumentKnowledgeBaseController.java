package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentKnowledgeBaseService;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/documents")
public class DocumentKnowledgeBaseController {
    private final DocumentKnowledgeBaseService service;

    public DocumentKnowledgeBaseController(DocumentKnowledgeBaseService service) {
        this.service = service;
    }

    @PutMapping("/{documentId}/knowledge-base")
    public DocumentSummary move(@PathVariable String documentId, @RequestBody MoveRequest body,
            HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return service.move(documentId, body.knowledgeBaseId(), user.userId());
    }

    public record MoveRequest(String knowledgeBaseId) {}
}
