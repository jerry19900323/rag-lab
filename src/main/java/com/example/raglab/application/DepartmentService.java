package com.example.raglab.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DepartmentService {
    private final JdbcTemplate jdbc;

    public DepartmentService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Department(String departmentId, String name, String status,
            Instant createdAt, Instant updatedAt) {}

    public List<Department> list() {
        return jdbc.query("SELECT department_id, name, status, created_at, updated_at "
                        + "FROM rag_departments ORDER BY name, department_id",
                (rs, row) -> new Department(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant(), rs.getTimestamp(5).toInstant()));
    }

    public Department get(String id) {
        return list().stream().filter(department -> department.departmentId().equals(id))
                .findFirst().orElseThrow(DepartmentNotFoundException::new);
    }

    public void requireActive(String id) {
        if (id == null) return;
        if (!"ACTIVE".equals(get(id).status()))
            throw new IllegalArgumentException("Department is inactive");
    }

    public Department create(String name) {
        String normalized = name(name);
        String id = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(Instant.now());
        try {
            jdbc.update("INSERT INTO rag_departments (department_id, name, status, created_at, updated_at) "
                    + "VALUES (?, ?, 'ACTIVE', ?, ?)", id, normalized, now, now);
        } catch (DuplicateKeyException exception) {
            throw new ManagementConflictException("Department name already exists");
        }
        return get(id);
    }

    public Department update(String id, String name, String status) {
        get(id);
        String normalized = name(name);
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status))
            throw new IllegalArgumentException("status must be ACTIVE or DISABLED");
        try {
            jdbc.update("UPDATE rag_departments SET name = ?, status = ?, updated_at = ? "
                    + "WHERE department_id = ?", normalized, status, Timestamp.from(Instant.now()), id);
        } catch (DuplicateKeyException exception) {
            throw new ManagementConflictException("Department name already exists");
        }
        return get(id);
    }

    @Transactional
    public void delete(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("departmentId is required");
        List<String> rows = jdbc.queryForList(
                "SELECT department_id FROM rag_departments WHERE department_id = ? FOR UPDATE", String.class, id);
        if (rows.isEmpty()) throw new DepartmentNotFoundException();
        int userCount = count("SELECT COUNT(*) FROM rag_users WHERE department_id = ?", id);
        int baseCount = count("SELECT COUNT(DISTINCT knowledge_base_id) "
                + "FROM rag_knowledge_base_department_grants WHERE department_id = ?", id);
        if (userCount > 0 || baseCount > 0)
            throw new ManagementConflictException(deletionConflict(userCount, baseCount));
        try {
            jdbc.update("DELETE FROM rag_departments WHERE department_id = ?", id);
        } catch (DataIntegrityViolationException conflict) {
            throw new ManagementConflictException("This department still has user assignments or knowledge base "
                    + "authorization grants. Unassign or reassign the users and remove its grants before deleting it.");
        }
    }

    private int count(String sql, String id) {
        Integer result = jdbc.queryForObject(sql, Integer.class, id);
        return result == null ? 0 : result;
    }

    private String deletionConflict(int users, int bases) {
        List<String> bindings = new java.util.ArrayList<>();
        if (users > 0) bindings.add(users + (users == 1 ? " assigned user" : " assigned users"));
        if (bases > 0) bindings.add("authorization grants on " + bases
                + (bases == 1 ? " knowledge base" : " knowledge bases"));
        List<String> actions = new java.util.ArrayList<>();
        if (users > 0) actions.add("unassign or reassign the users");
        if (bases > 0) actions.add("remove this department from those knowledge base policies");
        return "This department still has " + String.join(" and ", bindings) + ". First "
                + String.join(" and ", actions) + " before deleting it.";
    }

    private String name(String value) {
        if (value == null || value.isBlank() || value.strip().length() > 120)
            throw new IllegalArgumentException("name must contain 1 to 120 characters");
        return value.strip();
    }
}
