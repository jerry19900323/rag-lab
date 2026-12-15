package com.example.raglab.application;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import java.sql.Timestamp;
import java.time.Instant;

/** Global document groups with administrator-managed department grants. */
@Service
public class KnowledgeBaseService {
    public static final String DEFAULT_ID = "00000000-0000-0000-0000-000000000000";
    private final JdbcTemplate jdbc;

    public KnowledgeBaseService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<KnowledgeBase> list() {
        return jdbc.query("SELECT knowledge_base_id, name, created_at, updated_at, description, "
                        + "company_readable, legacy_review_required FROM rag_knowledge_bases "
                        + "ORDER BY created_at, knowledge_base_id",
                (rs, row) -> new KnowledgeBase(rs.getString(1), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(),
                        rs.getString(5), rs.getBoolean(6), rs.getBoolean(7),
                        grantIds(rs.getString(1), "READ"), grantIds(rs.getString(1), "MAINTAIN")));
    }

    public KnowledgeBase get(String id) {
        require(id);
        return list().stream().filter(base -> base.knowledgeBaseId().equals(id)).findFirst()
                .orElseThrow(() -> new KnowledgeBaseNotFoundException(id));
    }

    private List<String> grantIds(String id, String type) {
        return jdbc.query("SELECT department_id FROM rag_knowledge_base_department_grants "
                        + "WHERE knowledge_base_id = ? AND grant_type = ? ORDER BY department_id",
                (rs, row) -> rs.getString(1), id, type);
    }

    public KnowledgeBase create(String name) {
        if (name == null || name.isBlank() || name.strip().length() > 120)
            throw new IllegalArgumentException("name must contain 1 to 120 characters");
        KnowledgeBase value = new KnowledgeBase(UUID.randomUUID().toString(), name.strip(), Instant.now());
        try {
            jdbc.update("INSERT INTO rag_knowledge_bases (knowledge_base_id, name, description, "
                            + "company_readable, legacy_review_required, created_at, updated_at) "
                            + "VALUES (?, ?, '', FALSE, FALSE, ?, ?)",
                    value.knowledgeBaseId(), value.name(), Timestamp.from(value.createdAt()),
                    Timestamp.from(value.createdAt()));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new KnowledgeBaseConflictException();
        }
        return get(value.knowledgeBaseId());
    }

    @org.springframework.transaction.annotation.Transactional
    public KnowledgeBase create(String name, String description, boolean companyReadable,
            boolean legacyReviewRequired,
            List<String> readDepartmentIds, List<String> maintainDepartmentIds, DepartmentService departments) {
        KnowledgeBase created = create(name);
        update(created.knowledgeBaseId(), name, description == null ? "" : description);
        return authorize(created.knowledgeBaseId(), companyReadable, legacyReviewRequired,
                readDepartmentIds, maintainDepartmentIds, departments);
    }

    public KnowledgeBase update(String id, String name, String description) {
        require(id);
        if (name == null || name.isBlank() || name.strip().length() > 120)
            throw new IllegalArgumentException("name must contain 1 to 120 characters");
        if (description == null || description.length() > 1000)
            throw new IllegalArgumentException("description must not exceed 1000 characters");
        try {
            jdbc.update("UPDATE rag_knowledge_bases SET name = ?, description = ?, updated_at = ? "
                            + "WHERE knowledge_base_id = ?", name.strip(), description.strip(),
                    Timestamp.from(Instant.now()), id);
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new KnowledgeBaseConflictException();
        }
        return get(id);
    }

    @org.springframework.transaction.annotation.Transactional
    public KnowledgeBase update(String id, String name, String description, boolean companyReadable,
            boolean legacyReviewRequired,
            List<String> readDepartmentIds, List<String> maintainDepartmentIds, DepartmentService departments) {
        update(id, name, description);
        return authorize(id, companyReadable, legacyReviewRequired,
                readDepartmentIds, maintainDepartmentIds, departments);
    }

    @org.springframework.transaction.annotation.Transactional
    public void delete(String id) {
        String resolved = require(id);
        if (DEFAULT_ID.equals(resolved))
            throw new ManagementConflictException("The default knowledge base cannot be deleted");
        Integer documentCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM rag_documents WHERE knowledge_base_id = ?", Integer.class, resolved);
        if (documentCount != null && documentCount > 0)
            throw new ManagementConflictException(documentBindingMessage(documentCount));
        try {
            if (jdbc.update("DELETE FROM rag_knowledge_bases WHERE knowledge_base_id = ?", resolved) == 0)
                throw new KnowledgeBaseNotFoundException(resolved);
        } catch (DataIntegrityViolationException conflict) {
            Integer currentCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM rag_documents WHERE knowledge_base_id = ?", Integer.class, resolved);
            throw new ManagementConflictException(documentBindingMessage(currentCount == null ? 0 : currentCount));
        }
    }

    private String documentBindingMessage(int count) {
        return "This knowledge base still has " + count + " bound "
                + (count == 1 ? "document" : "documents") + ". "
                + "Move them to another knowledge base or delete them before deleting this knowledge base.";
    }

    @org.springframework.transaction.annotation.Transactional
    public KnowledgeBase authorize(String id, boolean companyReadable, List<String> readDepartmentIds,
            List<String> maintainDepartmentIds, DepartmentService departments) {
        return authorize(id, companyReadable, get(id).legacyReviewRequired(),
                readDepartmentIds, maintainDepartmentIds, departments);
    }

    @org.springframework.transaction.annotation.Transactional
    public KnowledgeBase authorize(String id, boolean companyReadable, boolean legacyReviewRequired,
            List<String> readDepartmentIds, List<String> maintainDepartmentIds, DepartmentService departments) {
        require(id);
        List<String> readers = distinctIds(readDepartmentIds);
        List<String> maintainers = distinctIds(maintainDepartmentIds);
        for (String departmentId : readers) departments.requireActive(departmentId);
        for (String departmentId : maintainers) departments.requireActive(departmentId);
        jdbc.update("DELETE FROM rag_knowledge_base_department_grants WHERE knowledge_base_id = ?", id);
        for (String departmentId : readers)
            jdbc.update("INSERT INTO rag_knowledge_base_department_grants "
                    + "(knowledge_base_id, department_id, grant_type) VALUES (?, ?, 'READ')", id, departmentId);
        for (String departmentId : maintainers)
            jdbc.update("INSERT INTO rag_knowledge_base_department_grants "
                    + "(knowledge_base_id, department_id, grant_type) VALUES (?, ?, 'MAINTAIN')", id, departmentId);
        jdbc.update("UPDATE rag_knowledge_bases SET company_readable = ?, legacy_review_required = ?, "
                        + "updated_at = ? WHERE knowledge_base_id = ?",
                companyReadable, legacyReviewRequired, Timestamp.from(Instant.now()), id);
        return get(id);
    }

    private List<String> distinctIds(List<String> values) {
        if (values == null) return List.of();
        for (String value : values) {
            if (value == null) throw new IllegalArgumentException("department ID is required");
            try { UUID.fromString(value); }
            catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("department ID must be a UUID");
            }
        }
        return List.copyOf(new java.util.LinkedHashSet<>(values));
    }

    public String require(String id) {
        if (id == null) return DEFAULT_ID;
        if (id.isBlank()) throw new IllegalArgumentException("knowledgeBaseId must not be blank");
        try { UUID.fromString(id); } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("knowledgeBaseId must be a UUID");
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM rag_knowledge_bases WHERE knowledge_base_id = ?",
                Integer.class, id);
        if (count == null || count == 0) throw new KnowledgeBaseNotFoundException(id);
        return id;
    }

    public java.util.Optional<String> findDocumentBase(String documentId) {
        List<String> ids = jdbc.query("SELECT knowledge_base_id FROM rag_documents WHERE document_id = ?",
                (rs, row) -> rs.getString(1), documentId);
        return ids.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(ids.get(0));
    }

    public List<String> documentIds(String knowledgeBaseId) {
        String id = require(knowledgeBaseId);
        return jdbc.query("SELECT document_id FROM rag_documents WHERE knowledge_base_id = ? "
                        + "AND current_ingestion_id IS NOT NULL ORDER BY document_id",
                (rs, row) -> rs.getString(1), id);
    }
}
