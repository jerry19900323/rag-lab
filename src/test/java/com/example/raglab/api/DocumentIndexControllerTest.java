package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.DocumentIndexingResult;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.DocumentSummaryRefreshResult;
import com.example.raglab.infrastructure.elasticsearch.ChunkStoreException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.multipart.MultipartFile;

@WebMvcTest(DocumentIndexController.class)
@Import(ApiExceptionHandler.class)
class DocumentIndexControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DocumentIndexingService indexingService;

    @Test
    void shouldIndexNewDocumentAndReturnCreated() throws Exception {
        MockMultipartFile file = file();
        when(indexingService.index(any(MultipartFile.class), eq(null), eq(800), eq(100)))
                .thenReturn(result("doc-generated"));

        mockMvc.perform(multipart("/api/documents/index").file(file))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.documentId").value("doc-generated"))
                .andExpect(jsonPath("$.ingestionId").value("batch-001"))
                .andExpect(jsonPath("$.fileName").value("notes.txt"))
                .andExpect(jsonPath("$.chunkCount").value(1));
    }

    @Test
    void shouldPassExistingDocumentIdWhenReplacingDocument() throws Exception {
        MockMultipartFile file = file();
        when(indexingService.index(any(MultipartFile.class), eq("doc-existing"), eq(1000), eq(50)))
                .thenReturn(result("doc-existing"));

        mockMvc.perform(multipart("/api/documents/index")
                        .file(file)
                        .param("documentId", "doc-existing")
                        .param("maxCharacters", "1000")
                        .param("overlapCharacters", "50"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.documentId").value("doc-existing"));
    }

    @Test
    void shouldReturnBadGatewayWhenSearchIndexWriteFails() throws Exception {
        MockMultipartFile file = file();
        when(indexingService.index(any(MultipartFile.class), eq(null), eq(800), eq(100)))
                .thenThrow(new ChunkStoreException("bulk failed"));

        mockMvc.perform(multipart("/api/documents/index").file(file))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error")
                        .value("The document could not be stored in the search index"));
    }

    @Test
    void shouldExposeSummaryOnlyRebuildEndpoint() throws Exception {
        when(indexingService.regenerateSummary("doc-existing")).thenReturn(new DocumentSummaryRefreshResult(
                "doc-existing", "ing-current", "Updated summary", "GENERATED", "FULL", 2, 2));

        mockMvc.perform(post("/api/documents/doc-existing/summary/rebuild"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentVersion").value("ing-current"))
                .andExpect(jsonPath("$.status").value("GENERATED"))
                .andExpect(jsonPath("$.coverage").value("FULL"))
                .andExpect(jsonPath("$.summary").value("Updated summary"));
    }

    private MockMultipartFile file() {
        return new MockMultipartFile(
                "file", "notes.txt", "text/plain", "hello world".getBytes(StandardCharsets.UTF_8));
    }

    private DocumentIndexingResult result(String documentId) {
        return new DocumentIndexingResult(
                documentId,
                "batch-001",
                "notes.txt",
                "TEXT",
                "document-hash",
                11,
                1,
                Instant.parse("2026-10-31T14:00:00Z"));
    }
}
