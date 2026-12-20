package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@ExtendWith(MockitoExtension.class)
class AccountPasswordServiceTest {
    @Mock UserAccountStore users;
    @Mock JdbcTemplate jdbc;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();

    @Test
    void changesHashAndInvalidatesSessionsAfterCurrentPasswordCheck() {
        String hash = passwords.encode("current-password");
        when(users.findById(7)).thenReturn(Optional.of(new AuthUser(
                7, "alice", hash, "Alice", "ACTIVE")));
        when(jdbc.update(anyString(), anyString(), any(Timestamp.class), eq(7L), eq(hash)))
                .thenReturn(1);

        new AccountPasswordService(users, passwords, jdbc)
                .change(7, "current-password", "123456");

        verify(jdbc).update(contains("session_version = session_version + 1"),
                anyString(), any(Timestamp.class), eq(7L), eq(hash));
    }

    @Test
    void rejectsWrongCurrentPasswordWithoutWriting() {
        when(users.findById(7)).thenReturn(Optional.of(new AuthUser(
                7, "alice", passwords.encode("current-password"), "Alice", "ACTIVE")));

        assertThatThrownBy(() -> new AccountPasswordService(users, passwords, jdbc)
                .change(7, "wrong-password", "new-long-password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Current password is incorrect");
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsPasswordsShorterThanSixCharacters() {
        assertThatThrownBy(() -> new AccountPasswordService(users, passwords, jdbc)
                .change(7, "current-password", "12345"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("newPassword must contain at least 6 characters");
        verifyNoInteractions(users, jdbc);
    }
}
