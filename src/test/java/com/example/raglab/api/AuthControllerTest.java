package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthenticationService;
import com.example.raglab.application.AuthSessionService;
import com.example.raglab.application.CaptchaChallenge;
import com.example.raglab.application.CaptchaService;
import com.example.raglab.application.InvalidCaptchaException;
import com.example.raglab.application.InvalidCredentialsException;
import com.example.raglab.application.LoginResult;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.AccountPasswordService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AuthController.class)
@Import(ApiExceptionHandler.class)
class AuthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CaptchaService captchaService;

    @MockitoBean
    private AuthenticationService authenticationService;

    @MockitoBean
    private AuthSessionService sessionService;

    @MockitoBean
    private AccountPasswordService accountPasswords;

    @Test
    void shouldCreateCaptcha() throws Exception {
        when(captchaService.createChallenge())
                .thenReturn(new CaptchaChallenge("captcha-1", "data:image/png;base64,cG5n", 120));

        mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.captchaId").value("captcha-1"))
                .andExpect(jsonPath("$.imageDataUri").value("data:image/png;base64,cG5n"))
                .andExpect(jsonPath("$.expiresInSeconds").value(120));
    }

    @Test
    void shouldLogin() throws Exception {
        when(authenticationService.login("admin", "secret", "captcha-1", "ABCD"))
                .thenReturn(new LoginResult(
                        "session-token", "Bearer", 43_200,
                        new LoginResult.UserProfile(1, "admin", "Administrator")));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "admin",
                                  "password": "secret",
                                  "captchaId": "captcha-1",
                                  "captchaCode": "ABCD"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("session-token"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresInSeconds").value(43_200))
                .andExpect(jsonPath("$.user.username").value("admin"));
    }

    @Test
    void shouldReturnBadRequestForInvalidCaptcha() throws Exception {
        when(authenticationService.login(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new InvalidCaptchaException());

        performLogin().andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("The captcha is invalid or has expired"));
    }

    @Test
    void shouldReturnUnauthorizedForInvalidCredentials() throws Exception {
        when(authenticationService.login(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new InvalidCredentialsException());

        performLogin().andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("The username or password is incorrect"));
    }

    @Test
    void shouldReturnCurrentUser() throws Exception {
        AuthUser user = new AuthUser(7, "admin", "hash", "Administrator", "ACTIVE");

        mockMvc.perform(get("/api/auth/me")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(7))
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.displayName").value("Administrator"));
    }

    @Test
    void shouldLogoutCurrentSession() throws Exception {
        mockMvc.perform(post("/api/auth/logout")
                        .requestAttr(BearerAuthenticationFilter.TOKEN_ATTRIBUTE, "session-token"))
                .andExpect(status().isNoContent());

        verify(sessionService).delete("session-token");
    }

    @Test
    void shouldChangeOwnPassword() throws Exception {
        AuthUser user = new AuthUser(7, "alice", "hash", "Alice", "ACTIVE");

        mockMvc.perform(post("/api/auth/password/change")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"currentPassword":"old-password","newPassword":"new-long-password"}
                                """))
                .andExpect(status().isNoContent());

        verify(accountPasswords).change(7, "old-password", "new-long-password");
    }

    private org.springframework.test.web.servlet.ResultActions performLogin() throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"admin","password":"wrong","captchaId":"id","captchaCode":"code"}
                        """));
    }
}
