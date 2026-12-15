package com.example.raglab.application;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Changes the signed-in user's password after verifying the current password. */
@Service
public class AccountPasswordService {
    private final UserAccountStore users;
    private final PasswordEncoder passwords;
    private final JdbcTemplate jdbc;

    public AccountPasswordService(UserAccountStore users, PasswordEncoder passwords, JdbcTemplate jdbc) {
        this.users = users;
        this.passwords = passwords;
        this.jdbc = jdbc;
    }

    public void change(long userId, String currentPassword, String newPassword) {
        if (currentPassword == null || currentPassword.isBlank())
            throw new IllegalArgumentException("currentPassword is required");
        if (newPassword == null || newPassword.length() < 6)
            throw new IllegalArgumentException("newPassword must contain at least 6 characters");
        AuthUser user = users.findById(userId).orElseThrow(AccessDeniedException::new);
        if (!user.isActive() || !"INTERNAL".equals(user.accountSource()))
            throw new AccessDeniedException();
        if (!passwords.matches(currentPassword, user.passwordHash()))
            throw new IllegalArgumentException("Current password is incorrect");
        int changed = jdbc.update("UPDATE rag_users SET password_hash = ?, "
                        + "session_version = session_version + 1, updated_at = ? "
                        + "WHERE user_id = ? AND password_hash = ?",
                passwords.encode(newPassword), Timestamp.from(Instant.now()), userId, user.passwordHash());
        if (changed != 1) throw new IllegalArgumentException("Password changed concurrently; retry");
    }
}
