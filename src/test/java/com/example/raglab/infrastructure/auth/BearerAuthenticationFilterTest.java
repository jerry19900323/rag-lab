package com.example.raglab.infrastructure.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.application.AuthSessionService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.UserAccountStore;
import jakarta.servlet.FilterChain;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class BearerAuthenticationFilterTest {

    private final AuthSessionService sessionService = mock(AuthSessionService.class);
    private final UserAccountStore userAccountStore = mock(UserAccountStore.class);
    private final FilterChain filterChain = mock(FilterChain.class);
    private BearerAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        filter = new BearerAuthenticationFilter(sessionService, userAccountStore);
    }

    @Test
    void shouldRejectProtectedRequestWithoutToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, filterChain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("Authentication is required");
        verify(filterChain, never()).doFilter(request, response);
    }

    @Test
    void shouldResolveActiveUserAndContinue() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        request.addHeader("Authorization", "Bearer valid-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AuthUser user = new AuthUser(7, "admin", "hash", "Administrator", "ACTIVE");
        when(sessionService.findIdentity("valid-token"))
                .thenReturn(Optional.of(new AuthSessionService.SessionIdentity(7L, 1)));
        when(userAccountStore.findById(7)).thenReturn(Optional.of(user));

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE)).isEqualTo(user);
        assertThat(request.getAttribute(BearerAuthenticationFilter.TOKEN_ATTRIBUTE)).isEqualTo("valid-token");
    }

    @Test
    void shouldAllowPublicAuthenticationEndpoint() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/captcha");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
    }

    @Test
    void passwordResetVersionInvalidatesExistingToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        request.addHeader("Authorization", "Bearer old-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(sessionService.findIdentity("old-token"))
                .thenReturn(Optional.of(new AuthSessionService.SessionIdentity(7L, 1)));
        when(userAccountStore.findById(7)).thenReturn(Optional.of(new AuthUser(7, "user", "hash",
                "User", "ACTIVE", "USER", null, "INTERNAL", 2)));

        filter.doFilter(request, response, filterChain);

        assertThat(response.getStatus()).isEqualTo(401);
        verify(filterChain, never()).doFilter(request, response);
    }
}
