package com.example.raglab.api;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.ChunkSearchHit;
import com.example.raglab.application.ChunkSearchRequest;
import com.example.raglab.application.ChunkSearchService;
import com.example.raglab.application.PagedResult;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ChunkSearchController.class)
@Import(ApiExceptionHandler.class)
class ChunkSearchControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChunkSearchService service;

    @Test
    void returnsRankedChunks() throws Exception {
        ChunkSearchHit hit = new ChunkSearchHit(
                "doc-1", "ing-1", "guide.txt", "TEXT", 0,
                "Access policy", 0, 13, List.of(), 1.5);
        when(service.search(new ChunkSearchRequest("access", "doc-1", 0, 20)))
                .thenReturn(PagedResult.of(List.of(hit), 0, 20, 1));

        mockMvc.perform(get("/api/search").param("query", "access").param("documentId", "doc-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].documentId").value("doc-1"))
                .andExpect(jsonPath("$.items[0].content").value("Access policy"))
                .andExpect(jsonPath("$.items[0].score").value(1.5))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void rejectsBlankQuery() throws Exception {
        mockMvc.perform(get("/api/search").param("query", " "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("query must not be blank"));
    }

    @Test
    void forwardsMetadataFilterParametersToSearch() throws Exception {
        when(service.search(new ChunkSearchRequest("idempotency", null, 0, 20,
                java.util.Map.of("project_name", "Ledger"))))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));

        mockMvc.perform(get("/api/search").param("query", "idempotency")
                        .param("filter.project_name", "Ledger"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }
}
