package com.example.raglab.application;

import java.util.List;
import org.springframework.stereotype.Service;

/** Reads current account, department and grants on every request; never trusts client-supplied identity. */
@Service
public class AccessPolicyService {
    private final UserAccountStore users;
    private final DepartmentService departments;
    private final KnowledgeBaseService bases;
    private final DocumentMetadataQuery documents;

    public AccessPolicyService(UserAccountStore users, DepartmentService departments,
            KnowledgeBaseService bases, DocumentMetadataQuery documents) {
        this.users = users;
        this.departments = departments;
        this.bases = bases;
        this.documents = documents;
    }

    public List<String> readableBaseIds(long userId) {
        AuthUser user = activeInternalUser(userId);
        if (user.isAdmin()) return bases.list().stream().map(KnowledgeBase::knowledgeBaseId).toList();
        String departmentId = activeDepartmentId(user);
        return bases.list().stream().filter(base -> canRead(base, departmentId))
                .map(KnowledgeBase::knowledgeBaseId).toList();
    }

    public List<String> maintainableBaseIds(long userId) {
        AuthUser user = activeInternalUser(userId);
        if (user.isAdmin()) return bases.list().stream().map(KnowledgeBase::knowledgeBaseId).toList();
        String departmentId = activeDepartmentId(user);
        if (departmentId == null) return List.of();
        return bases.list().stream()
                .filter(base -> !base.legacyReviewRequired()
                        && base.maintainDepartmentIds().contains(departmentId))
                .map(KnowledgeBase::knowledgeBaseId).toList();
    }

    public List<String> readableDocumentIds(long userId) {
        return readableBaseIds(userId).stream().flatMap(id -> bases.documentIds(id).stream()).toList();
    }

    public void requireReadBase(long userId, String baseId) {
        KnowledgeBase base = bases.get(baseId);
        AuthUser user = activeInternalUser(userId);
        if (user.isAdmin()) return;
        if (!canRead(base, activeDepartmentId(user))) throw new AccessDeniedException();
    }

    public void requireMaintainBase(long userId, String baseId) {
        KnowledgeBase base = bases.get(baseId);
        AuthUser user = activeInternalUser(userId);
        if (user.isAdmin()) return;
        String departmentId = activeDepartmentId(user);
        if (base.legacyReviewRequired() || departmentId == null
                || !base.maintainDepartmentIds().contains(departmentId))
            throw new AccessDeniedException();
    }

    public DocumentSummary requireReadDocument(long userId, String documentId) {
        DocumentSummary document = documents.findDocument(documentId)
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
        requireReadBase(userId, document.knowledgeBaseId());
        return document;
    }

    public DocumentSummary requireMaintainDocument(long userId, String documentId) {
        DocumentSummary document = documents.findDocument(documentId)
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
        requireMaintainBase(userId, document.knowledgeBaseId());
        return document;
    }

    private AuthUser activeInternalUser(long userId) {
        AuthUser user = users.findById(userId).orElseThrow(AccessDeniedException::new);
        if (!user.isActive() || !"INTERNAL".equals(user.accountSource()))
            throw new AccessDeniedException();
        return user;
    }

    private String activeDepartmentId(AuthUser user) {
        String id = user.departmentId();
        if (id == null) return null;
        return departments.list().stream().anyMatch(department ->
                department.departmentId().equals(id) && "ACTIVE".equals(department.status())) ? id : null;
    }

    private boolean canRead(KnowledgeBase base, String departmentId) {
        return !base.legacyReviewRequired() && (base.companyReadable()
                || departmentId != null && (base.readDepartmentIds().contains(departmentId)
                || base.maintainDepartmentIds().contains(departmentId)));
    }
}
