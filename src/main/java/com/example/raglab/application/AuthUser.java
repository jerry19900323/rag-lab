package com.example.raglab.application;

/** User credentials and profile loaded from the relational store. */
public record AuthUser(
        long userId,
        String username,
        String passwordHash,
        String displayName,
        String status,
        String role,
        String departmentId,
        String accountSource,
        long sessionVersion) {

    public AuthUser(long userId, String username, String passwordHash, String displayName,
            String status, String role, String departmentId, String accountSource) {
        this(userId, username, passwordHash, displayName, status, role, departmentId, accountSource, 1);
    }

    public AuthUser(long userId, String username, String passwordHash, String displayName,
            String status, String role) {
        this(userId, username, passwordHash, displayName, status, role, null, "INTERNAL", 1);
    }

    public AuthUser(long userId, String username, String passwordHash, String displayName, String status) {
        this(userId, username, passwordHash, displayName, status, "USER", null, "INTERNAL", 1);
    }

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }
}
