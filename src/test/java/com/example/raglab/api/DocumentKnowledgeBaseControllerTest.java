package com.example.raglab.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentKnowledgeBaseService;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentKnowledgeBaseController.class)
@Import(ApiExceptionHandler.class)
class DocumentKnowledgeBaseControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean DocumentKnowledgeBaseService service;

    @Test
    void acceptsOnlyTargetBindingAndReturnsUpdatedDocument() throws Exception {
        when(service.move("doc-1", "target-id", 7)).thenReturn(new DocumentSummary(
                "doc-1", "manual.pdf", "PDF", "hash", 100, 2, "ing-1", "COMPLETED",
                Instant.EPOCH, Instant.EPOCH, "summary", null, null, "target-id"));

        mvc.perform(put("/api/documents/doc-1/knowledge-base")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"knowledgeBaseId\":\"target-id\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(7, "editor", "hash", "Editor", "ACTIVE", "USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.knowledgeBaseId").value("target-id"));
        verify(service).move("doc-1", "target-id", 7);
    }
}
