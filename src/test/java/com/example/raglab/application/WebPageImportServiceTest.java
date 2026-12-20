package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.infrastructure.document.DocumentParser;
import com.example.raglab.infrastructure.web.FetchedWebPage;
import com.example.raglab.infrastructure.web.WebPageClient;
import com.example.raglab.infrastructure.web.WebPageHtmlParser;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebPageImportServiceTest {

    private final WebPageClient pageClient = mock(WebPageClient.class);
    private final DocumentIndexingService indexingService = mock(DocumentIndexingService.class);
    private WebPageImportService service;

    @BeforeEach
    void setUp() {
        DocumentProcessingService processingService = new DocumentProcessingService(
                mock(DocumentParser.class), new StableTextChunker());
        service = new WebPageImportService(
                pageClient, new WebPageHtmlParser(), processingService,
                indexingService, new Sha256HashService());
    }

    @Test
    void shouldFollowSameOriginPaginationWhenEnabled() {
        when(pageClient.fetch(URI.create("https://example.com/articles")))
                .thenReturn(page("https://example.com/articles",
                        "<title>One</title><h1>First</h1><p>Page one body.</p><a rel=next href='/articles?page=2'>Next</a>"));
        when(pageClient.fetch(URI.create("https://example.com/articles?page=2")))
                .thenReturn(page("https://example.com/articles?page=2",
                        "<title>Two</title><h1>Second</h1><p>Page two body.</p>"));

        WebPagePreviewResult result = service.preview(request(true));

        assertThat(result.pages()).hasSize(2);
        assertThat(result.document().chunks())
                .extracting(chunk -> chunk.content())
                .anySatisfy(content -> assertThat(content).contains("First", "Page two body."));
        assertThat(result.document().chunks())
                .flatExtracting(chunk -> chunk.sourceReferences())
                .extracting(reference -> reference.sourceUrl())
                .contains("https://example.com/articles", "https://example.com/articles?page=2");
    }

    @Test
    void shouldNotFollowPaginationByDefault() {
        when(pageClient.fetch(URI.create("https://example.com/articles")))
                .thenReturn(page("https://example.com/articles",
                        "<title>One</title><p>Page one.</p><a rel=next href='?page=2'>Next</a>"));

        WebPagePreviewResult result = service.preview(request(false));

        assertThat(result.pages()).hasSize(1);
    }

    @Test
    void shouldCommitProcessedWebDocument() {
        when(pageClient.fetch(URI.create("https://example.com/articles")))
                .thenReturn(page("https://example.com/articles", "<title>One</title><p>Body.</p>"));
        DocumentIndexingResult indexed = new DocumentIndexingResult(
                "web-doc", "ing-1", "example.com.html", "HTML", "hash", 5, 1, Instant.EPOCH);
        when(indexingService.indexProcessed(any(), eq("web-doc"), any(), anyString(), anyString(), anyString()))
                .thenReturn(indexed);

        WebPageImportRequest request = new WebPageImportRequest(
                "https://example.com/articles", false, 10, "web-doc", 800, 100);
        WebPageIndexingResult result = service.index(request);

        assertThat(result.document()).isEqualTo(indexed);
        verify(indexingService).indexProcessed(any(), eq("web-doc"), any(),
                eq("WEB_PAGE"), eq("https://example.com/articles"), eq("text/html"));
    }

    private WebPageImportRequest request(boolean pagination) {
        return new WebPageImportRequest(
                "https://example.com/articles", pagination, 10, null, 800, 100);
    }

    private FetchedWebPage page(String url, String html) {
        return new FetchedWebPage(
                URI.create(url), html.getBytes(StandardCharsets.UTF_8), "text/html; charset=UTF-8");
    }
}
