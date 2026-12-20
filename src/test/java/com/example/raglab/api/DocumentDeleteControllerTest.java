package com.example.raglab.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentDeletionService;
import com.example.raglab.application.DocumentNotFoundException;
import com.example.raglab.infrastructure.elasticsearch.ChunkDeleteException;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentDeleteController.class)
@Import(ApiExceptionHandler.class)
class DocumentDeleteControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private DocumentDeletionService service;

    @Test
    void administratorCanDeleteIndexedDocument() throws Exception {
        mockMvc.perform(delete("/api/documents/doc-1")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isNoContent());
        verify(service).delete("doc-1");
    }

    @Test
    void ordinaryUserCannotDelete() throws Exception {
        mockMvc.perform(delete("/api/documents/doc-1")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Administrator access is required"));
    }

    @Test
    void reportsMissingDocument() throws Exception {
        doThrow(new DocumentNotFoundException("missing")).when(service).delete("missing");
        mockMvc.perform(delete("/api/documents/missing")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    void reportsSearchIndexDeletionFailure() throws Exception {
        doThrow(new ChunkDeleteException("failed")).when(service).delete("doc-1");
        mockMvc.perform(delete("/api/documents/doc-1")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("The document could not be deleted from the search index"));
    }

    private AuthUser user(String role) {
        return new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", role);
    }
}
