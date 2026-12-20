package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.example.raglab.application.DocumentIndexingResult;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.KnowledgeBaseService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentIndexController.class)
@Import(ApiExceptionHandler.class)
class DocumentIndexKnowledgeBaseControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private DocumentIndexingService indexing;
    @MockitoBean private KnowledgeBaseService bases;
    private static final String BASE = "11111111-1111-1111-1111-111111111111";

    @Test
    void selectedBaseIsPassedToIngestion() throws Exception {
        when(bases.require(BASE)).thenReturn(BASE);
        when(indexing.index(any(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(800), org.mockito.ArgumentMatchers.eq(100),
                org.mockito.ArgumentMatchers.eq(BASE)))
                .thenReturn(new DocumentIndexingResult("doc", "ing", "file.txt", "TEXT", "hash", 4, 1,
                        Instant.EPOCH, "summary", "GENERATED", "FULL", BASE));
        mvc.perform(multipart("/api/documents/index").file(file()).param("knowledgeBaseId", BASE))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.knowledgeBaseId").value(BASE));
    }

    @Test
    void replacementCannotSilentlyMoveToAnotherBase() throws Exception {
        when(bases.require(BASE)).thenReturn(BASE);
        when(bases.findDocumentBase("doc")).thenReturn(
                java.util.Optional.of(KnowledgeBaseService.DEFAULT_ID));
        mvc.perform(multipart("/api/documents/index").file(file()).param("documentId", "doc")
                        .param("knowledgeBaseId", BASE))
                .andExpect(status().isBadRequest());
    }

    @Test
    void oldUploadWithCustomNewDocumentIdUsesDefaultBase() throws Exception {
        when(bases.require(null)).thenReturn(KnowledgeBaseService.DEFAULT_ID);
        when(bases.findDocumentBase("custom-id")).thenReturn(java.util.Optional.empty());
        when(indexing.index(any(), org.mockito.ArgumentMatchers.eq("custom-id"),
                org.mockito.ArgumentMatchers.eq(800), org.mockito.ArgumentMatchers.eq(100),
                org.mockito.ArgumentMatchers.eq(KnowledgeBaseService.DEFAULT_ID)))
                .thenReturn(new DocumentIndexingResult("custom-id", "ing", "file.txt", "TEXT", "hash", 4, 1,
                        Instant.EPOCH, "summary", "GENERATED", "FULL", KnowledgeBaseService.DEFAULT_ID));
        mvc.perform(multipart("/api/documents/index").file(file()).param("documentId", "custom-id"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.knowledgeBaseId").value(KnowledgeBaseService.DEFAULT_ID));
    }

    private MockMultipartFile file() {
        return new MockMultipartFile("file", "file.txt", "text/plain", "text".getBytes());
    }
}
