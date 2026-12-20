package com.example.raglab.api;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.KnowledgeBase;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(KnowledgeBaseController.class)
@Import(ApiExceptionHandler.class)
class KnowledgeBaseControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private KnowledgeBaseService service;

    @Test
    void listsExistingBasesForAuthenticatedUsers() throws Exception {
        when(service.list()).thenReturn(List.of(new KnowledgeBase("id", "name", Instant.EPOCH)));
        mvc.perform(get("/api/knowledge-bases")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].knowledgeBaseId").value("id"));
    }

    @Test
    void onlyAdminCreatesBase() throws Exception {
        mvc.perform(post("/api/knowledge-bases").contentType("application/json")
                        .content("{\"name\":\"manuals\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER")))
                .andExpect(status().isForbidden());
        when(service.create("manuals"))
                .thenReturn(new KnowledgeBase("new-id", "manuals", Instant.EPOCH));
        mvc.perform(post("/api/knowledge-bases").contentType("application/json")
                        .content("{\"name\":\"manuals\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.knowledgeBaseId").value("new-id"));
    }

    @Test
    void createsBaseAndAuthorizationFromOneRequest() throws Exception {
        mvc.perform(post("/api/knowledge-bases").contentType("application/json")
                        .content("{\"name\":\"manuals\",\"description\":\"Guides\","
                                + "\"companyReadable\":false,\"legacyReviewRequired\":true,\"readDepartmentIds\":[],"
                                + "\"maintainDepartmentIds\":[\"dept-1\"]}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isCreated());
        verify(service).create("manuals", "Guides", false, true, List.of(), List.of("dept-1"), null);
    }

    @Test
    void updatesAndListsReviewStatus() throws Exception {
        KnowledgeBase base = new KnowledgeBase("base", "manuals", Instant.EPOCH, Instant.EPOCH,
                "Guides", false, true, List.of(), List.of());
        when(service.list()).thenReturn(List.of(base));
        mvc.perform(get("/api/knowledge-bases")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].legacyReviewRequired").value(true));

        mvc.perform(put("/api/knowledge-bases/base").contentType("application/json")
                        .content("{\"name\":\"manuals\",\"description\":\"Guides\","
                                + "\"companyReadable\":false,\"legacyReviewRequired\":false,"
                                + "\"readDepartmentIds\":[],\"maintainDepartmentIds\":[]}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isOk());
        verify(service).update("base", "manuals", "Guides", false, false, List.of(), List.of(), null);
    }

    @Test
    void combinedUpdateWithoutReviewStatusPreservesExistingValue() throws Exception {
        when(service.get("base")).thenReturn(new KnowledgeBase("base", "manuals", Instant.EPOCH,
                Instant.EPOCH, "Guides", false, true, List.of(), List.of()));
        mvc.perform(put("/api/knowledge-bases/base").contentType("application/json")
                        .content("{\"name\":\"manuals\",\"description\":\"Guides\","
                                + "\"companyReadable\":false,\"readDepartmentIds\":[],"
                                + "\"maintainDepartmentIds\":[]}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isOk());
        verify(service).update("base", "manuals", "Guides", false, true, List.of(), List.of(), null);
    }

    @Test
    void documentMaintainerCannotChangeDepartmentAuthorization() throws Exception {
        mvc.perform(put("/api/knowledge-bases/base/authorization").contentType("application/json")
                        .content("{\"companyReadable\":true,\"readDepartmentIds\":[],"
                                + "\"maintainDepartmentIds\":[]}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(7, "maintainer", "hash", "User", "ACTIVE", "USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyAdminCanDeleteBase() throws Exception {
        mvc.perform(delete("/api/knowledge-bases/base")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER")))
                .andExpect(status().isForbidden());
        verify(service, never()).delete(anyString());

        mvc.perform(delete("/api/knowledge-bases/base")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN")))
                .andExpect(status().isNoContent());
        verify(service).delete("base");
    }
}
