package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.DocumentIndexingResult;
import com.example.raglab.application.DocumentProcessingResult;
import com.example.raglab.application.WebPageImportService;
import com.example.raglab.application.WebPageIndexingResult;
import com.example.raglab.application.WebPageInfo;
import com.example.raglab.application.WebPagePreviewResult;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(WebPageImportController.class)
class WebPageImportControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private WebPageImportService service;

    @Test
    void shouldPreviewWebPage() throws Exception {
        when(service.preview(any())).thenReturn(new WebPagePreviewResult(
                "https://example.com", false,
                List.of(new WebPageInfo(1, "https://example.com", "Example")),
                new DocumentProcessingResult("example.com.html", "HTML", 4, 0, 800, 100, List.of())));

        mockMvc.perform(post("/api/web-pages/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paginationFollowed").value(false))
                .andExpect(jsonPath("$.pages[0].title").value("Example"));
    }

    @Test
    void shouldIndexWebPage() throws Exception {
        when(service.index(any())).thenReturn(new WebPageIndexingResult(
                "https://example.com", true,
                List.of(new WebPageInfo(1, "https://example.com", "Example")),
                new DocumentIndexingResult(
                        "doc-1", "ing-1", "example.com.html", "HTML", "hash", 4, 1, Instant.EPOCH)));

        mockMvc.perform(post("/api/web-pages/index")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com\",\"followPagination\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.document.documentId").value("doc-1"));
    }
}
