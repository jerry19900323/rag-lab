package com.example.raglab.api;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.DocumentNotFoundException;
import com.example.raglab.application.DocumentQueryService;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.application.IngestionSummary;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentQueryController.class)
@Import(ApiExceptionHandler.class)
class DocumentQueryControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DocumentQueryService queryService;

    @Test
    void shouldListDocuments() throws Exception {
        when(queryService.listDocuments(0, 20, null, null, 7L))
                .thenReturn(PagedResult.of(List.of(document()), 0, 20, 1));

        mockMvc.perform(get("/api/documents").requestAttr(
                        BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].documentId").value("doc-001"))
                .andExpect(jsonPath("$.items[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1));
    }

    @Test
    void shouldExposeProcessingDocumentWithNullableCompletionFieldsInListAndDetail() throws Exception {
        DocumentSummary processing = new DocumentSummary(
                "doc-pending", "notes.txt", "TEXT", "hash", 100, 1,
                null, "PROCESSING", Instant.EPOCH, Instant.EPOCH);
        when(queryService.listDocuments(0, 20, null, null, 7L))
                .thenReturn(PagedResult.of(List.of(processing), 0, 20, 1));
        when(queryService.getDocument("doc-pending", 7L)).thenReturn(processing);

        mockMvc.perform(get("/api/documents").requestAttr(
                        BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].status").value("PROCESSING"))
                .andExpect(jsonPath("$.items[0].summary").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.items[0].currentIngestionId")
                        .value(org.hamcrest.Matchers.nullValue()));

        mockMvc.perform(get("/api/documents/doc-pending").requestAttr(
                        BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.summaryStatus").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void shouldForwardDocumentSearchKeyword() throws Exception {
        when(queryService.listDocuments(0, 20, "handbook", null, 7L))
                .thenReturn(PagedResult.of(List.of(document()), 0, 20, 1));

        mockMvc.perform(get("/api/documents").param("document", "handbook")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void shouldSearchReplacementTargetsByName() throws Exception {
        when(queryService.findReplacementTargets(0, 20, "handbook", null, 7L))
                .thenReturn(PagedResult.of(List.of(document()), 0, 20, 1));

        mockMvc.perform(get("/api/documents/replacement-targets").param("document", "handbook")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].documentId").value("doc-001"));
    }

    @Test
    void shouldGetDocumentDetails() throws Exception {
        when(queryService.getDocument("doc-001", 7L)).thenReturn(document());

        mockMvc.perform(get("/api/documents/doc-001")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fileName").value("notes.txt"))
                .andExpect(jsonPath("$.currentIngestionId").value("batch-001"));
    }

    @Test
    void shouldListDocumentIngestions() throws Exception {
        IngestionSummary ingestion = new IngestionSummary(
                "batch-001", "doc-001", "hash", "COMPLETED",
                100, 1, null, Instant.EPOCH, Instant.EPOCH);
        when(queryService.listIngestions("doc-001", 0, 20, 7L))
                .thenReturn(PagedResult.of(List.of(ingestion), 0, 20, 1));

        mockMvc.perform(get("/api/documents/doc-001/ingestions")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].ingestionId").value("batch-001"))
                .andExpect(jsonPath("$.items[0].status").value("COMPLETED"));
    }

    @Test
    void shouldReturnNotFoundForUnknownDocument() throws Exception {
        when(queryService.getDocument("missing", 7L))
                .thenThrow(new DocumentNotFoundException("missing"));

        mockMvc.perform(get("/api/documents/missing")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Document missing was not found"));
    }

    private DocumentSummary document() {
        return new DocumentSummary(
                "doc-001", "notes.txt", "TEXT", "hash", 100, 1,
                "batch-001", "COMPLETED", Instant.EPOCH, Instant.EPOCH);
    }

    private AuthUser user() {
        return new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER");
    }
}
