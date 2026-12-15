package com.example.raglab.api;

import com.example.raglab.application.AdminRequiredException;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.KnowledgeBase;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.AccessDeniedException;
import com.example.raglab.application.DepartmentService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeBaseController {
    private final KnowledgeBaseService service;
    private final AccessPolicyService access;
    private final DepartmentService departments;
    public KnowledgeBaseController(KnowledgeBaseService service) {
        this.service = service;
        this.access = null;
        this.departments = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KnowledgeBaseController(KnowledgeBaseService service,
            org.springframework.beans.factory.ObjectProvider<AccessPolicyService> access,
            org.springframework.beans.factory.ObjectProvider<DepartmentService> departments) {
        this.service = service;
        this.access = access.getIfAvailable();
        this.departments = departments.getIfAvailable();
    }

    public List<KnowledgeBase> list() { return service.list(); }

    @GetMapping
    public List<KnowledgeBaseView> list(HttpServletRequest request) {
        AuthUser user = actor(request);
        List<String> readable = access == null ? List.of() : access.readableBaseIds(user.userId());
        List<String> maintainable = access == null ? List.of() : access.maintainableBaseIds(user.userId());
        return service.list().stream()
                .filter(base -> access == null || user.isAdmin() || readable.contains(base.knowledgeBaseId()))
                .map(base -> view(base, readable, maintainable, user.isAdmin())).toList();
    }

    @GetMapping("/{knowledgeBaseId}")
    public KnowledgeBaseView get(@PathVariable String knowledgeBaseId, HttpServletRequest request) {
        AuthUser user = actor(request);
        KnowledgeBase base = service.get(knowledgeBaseId);
        List<String> readable = access == null ? List.of() : access.readableBaseIds(user.userId());
        if (access != null && !user.isAdmin() && !readable.contains(knowledgeBaseId))
            throw new AccessDeniedException();
        return view(base, readable, access == null ? List.of()
                : access.maintainableBaseIds(user.userId()), user.isAdmin());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public KnowledgeBase create(@RequestBody CreateRequest body, HttpServletRequest request) {
        requireAdmin(request);
        if (body == null) throw new IllegalArgumentException("Knowledge base request is required");
        if (body.companyReadable() == null && body.description() == null
                && body.legacyReviewRequired() == null
                && body.readDepartmentIds() == null && body.maintainDepartmentIds() == null)
            return service.create(body.name());
        if (body.companyReadable() == null)
            throw new IllegalArgumentException("companyReadable is required when creating authorization");
        return service.create(body.name(), body.description(), body.companyReadable(),
                Boolean.TRUE.equals(body.legacyReviewRequired()),
                body.readDepartmentIds(), body.maintainDepartmentIds(), departments);
    }

    @PutMapping("/{knowledgeBaseId}")
    public KnowledgeBase update(@PathVariable String knowledgeBaseId, @RequestBody UpdateRequest body,
            HttpServletRequest request) {
        requireAdmin(request);
        if (body.companyReadable() == null && body.legacyReviewRequired() == null
                && body.readDepartmentIds() == null
                && body.maintainDepartmentIds() == null)
            return service.update(knowledgeBaseId, body.name(), body.description());
        if (body.companyReadable() == null)
            throw new IllegalArgumentException("companyReadable is required when updating authorization");
        boolean reviewRequired = body.legacyReviewRequired() == null
                ? service.get(knowledgeBaseId).legacyReviewRequired()
                : body.legacyReviewRequired();
        return service.update(knowledgeBaseId, body.name(), body.description(), body.companyReadable(),
                reviewRequired,
                body.readDepartmentIds(), body.maintainDepartmentIds(), departments);
    }

    @DeleteMapping("/{knowledgeBaseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String knowledgeBaseId, HttpServletRequest request) {
        requireAdmin(request);
        service.delete(knowledgeBaseId);
    }

    @PutMapping("/{knowledgeBaseId}/authorization")
    public KnowledgeBase authorize(@PathVariable String knowledgeBaseId, @RequestBody AuthorizationRequest body,
            HttpServletRequest request) {
        requireAdmin(request);
        if (body == null || body.companyReadable() == null)
            throw new IllegalArgumentException("companyReadable is required");
        return service.authorize(knowledgeBaseId, body.companyReadable(), body.readDepartmentIds(),
                body.maintainDepartmentIds(), departments);
    }

    private AuthUser actor(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new AccessDeniedException();
        return user;
    }

    private void requireAdmin(HttpServletRequest request) {
        if (!actor(request).isAdmin()) throw new AdminRequiredException();
    }

    private KnowledgeBaseView view(KnowledgeBase base, List<String> readable,
            List<String> maintainable, boolean admin) {
        return new KnowledgeBaseView(base.knowledgeBaseId(), base.name(), base.description(),
                base.createdAt(), base.updatedAt(), base.companyReadable(), base.legacyReviewRequired(),
                base.readDepartmentIds(), base.maintainDepartmentIds(),
                readable.contains(base.knowledgeBaseId()), maintainable.contains(base.knowledgeBaseId()), admin);
    }

    public record CreateRequest(String name, String description, Boolean companyReadable,
            Boolean legacyReviewRequired,
            List<String> readDepartmentIds, List<String> maintainDepartmentIds) {}
    public record UpdateRequest(String name, String description, Boolean companyReadable,
            Boolean legacyReviewRequired,
            List<String> readDepartmentIds, List<String> maintainDepartmentIds) {}
    public record AuthorizationRequest(Boolean companyReadable, List<String> readDepartmentIds,
            List<String> maintainDepartmentIds) {}
    public record KnowledgeBaseView(String knowledgeBaseId, String name, String description,
            java.time.Instant createdAt, java.time.Instant updatedAt, boolean companyReadable,
            boolean legacyReviewRequired, List<String> readDepartmentIds, List<String> maintainDepartmentIds,
            boolean canRead, boolean canMaintain, boolean canManageAuthorization) {}
}
