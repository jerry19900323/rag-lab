package com.example.raglab.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class UserManagementService {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final DepartmentService departments;

    public UserManagementService(JdbcTemplate jdbc, PasswordEncoder passwords, DepartmentService departments) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.departments = departments;
    }

    public record ManagedUser(long userId, String username, String displayName, String status,
            String role, String departmentId, String accountSource, Instant createdAt, Instant updatedAt) {}

    public List<ManagedUser> list() {
        return jdbc.query("SELECT user_id, username, display_name, status, role, department_id, "
                        + "account_source, created_at, updated_at FROM rag_users ORDER BY user_id",
                (rs, row) -> new ManagedUser(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getTimestamp(8).toInstant(), rs.getTimestamp(9).toInstant()));
    }

    public ManagedUser get(long id) {
        return list().stream().filter(user -> user.userId() == id)
                .findFirst().orElseThrow(UserNotFoundException::new);
    }

    public ManagedUser create(String username, String displayName, String password, String role,
            String departmentId) {
        if (username == null || !username.matches("[A-Za-z0-9._-]{3,64}"))
            throw new IllegalArgumentException("username must be 3 to 64 letters, digits, dots, underscores or hyphens");
        departments.requireActive(departmentId);
        Timestamp now = Timestamp.from(Instant.now());
        try {
            jdbc.update("INSERT INTO rag_users (username, password_hash, display_name, status, role, "
                            + "department_id, account_source, created_at, updated_at) "
                            + "VALUES (?, ?, ?, 'ACTIVE', ?, ?, 'INTERNAL', ?, ?)",
                    username, passwords.encode(password(password)), displayName(displayName), role(role),
                    departmentId, now, now);
        } catch (DuplicateKeyException exception) {
            throw new ManagementConflictException("Username already exists");
        }
        return list().stream().filter(user -> user.username().equals(username)).findFirst().orElseThrow();
    }

    public ManagedUser update(long id, String displayName, String role) {
        get(id);
        jdbc.update("UPDATE rag_users SET display_name = ?, role = ?, updated_at = ? WHERE user_id = ?",
                displayName(displayName), role(role), Timestamp.from(Instant.now()), id);
        return get(id);
    }

    public ManagedUser status(long id, String status) {
        get(id);
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status))
            throw new IllegalArgumentException("status must be ACTIVE or DISABLED");
        jdbc.update("UPDATE rag_users SET status = ?, updated_at = ? WHERE user_id = ?",
                status, Timestamp.from(Instant.now()), id);
        return get(id);
    }

    public ManagedUser department(long id, String departmentId) {
        get(id);
        departments.requireActive(departmentId);
        jdbc.update("UPDATE rag_users SET department_id = ?, updated_at = ? WHERE user_id = ?",
                departmentId, Timestamp.from(Instant.now()), id);
        return get(id);
    }

    public void resetPassword(long id, String password) {
        get(id);
        jdbc.update("UPDATE rag_users SET password_hash = ?, session_version = session_version + 1, "
                        + "updated_at = ? WHERE user_id = ?",
                passwords.encode(password(password)), Timestamp.from(Instant.now()), id);
    }

    private String password(String value) {
        if (value == null || value.length() < 6)
            throw new IllegalArgumentException("password must contain at least 6 characters");
        return value;
    }

    private String displayName(String value) {
        if (value == null || value.isBlank() || value.strip().length() > 128)
            throw new IllegalArgumentException("displayName must contain 1 to 128 characters");
        return value.strip();
    }

    private String role(String value) {
        if (!"USER".equals(value) && !"ADMIN".equals(value))
            throw new IllegalArgumentException("role must be USER or ADMIN");
        return value;
    }
}
