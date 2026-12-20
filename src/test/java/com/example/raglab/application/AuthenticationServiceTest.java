package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@ExtendWith(MockitoExtension.class)
class AuthenticationServiceTest {

    @Mock
    private CaptchaService captchaService;
    @Mock
    private UserAccountStore userAccountStore;
    @Mock
    private AuthSessionService sessionService;

    private AuthenticationService authenticationService;

    @BeforeEach
    void setUp() {
        authenticationService = new AuthenticationService(
                captchaService, userAccountStore, new BCryptPasswordEncoder(), sessionService);
    }

    @Test
    void shouldCreateSessionForValidCredentials() {
        AuthUser user = new AuthUser(
                7, "admin", new BCryptPasswordEncoder().encode("secret"), "Administrator", "ACTIVE");
        when(userAccountStore.findByUsername("admin")).thenReturn(Optional.of(user));
        when(sessionService.create(user)).thenReturn(new AuthSessionService.Session("token", 3600));

        LoginResult result = authenticationService.login(" admin ", "secret", "captcha", "ABCD");

        verify(captchaService).validateAndConsume("captcha", "ABCD");
        assertThat(result.accessToken()).isEqualTo("token");
        assertThat(result.user().username()).isEqualTo("admin");
    }

    @Test
    void shouldRejectWrongPassword() {
        AuthUser user = new AuthUser(
                7, "admin", new BCryptPasswordEncoder().encode("secret"), "Administrator", "ACTIVE");
        when(userAccountStore.findByUsername("admin")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authenticationService.login("admin", "wrong", "captcha", "ABCD"))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void shouldRejectDisabledAccount() {
        AuthUser user = new AuthUser(
                7, "admin", new BCryptPasswordEncoder().encode("secret"), "Administrator", "DISABLED");
        when(userAccountStore.findByUsername("admin")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authenticationService.login("admin", "secret", "captcha", "ABCD"))
                .isInstanceOf(InvalidCredentialsException.class);
    }
}
