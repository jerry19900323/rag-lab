package com.example.raglab.infrastructure.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebPageHtmlParserTest {

    private final WebPageHtmlParser parser = new WebPageHtmlParser();

    @Test
    void shouldExtractReadableContentPaginationAndSourceMetadata() {
        String html = """
                <html><head><title>Guide</title></head><body>
                <nav>Ignored navigation</nav>
                <h1>Introduction</h1><p>Useful content.</p>
                <a rel="next" href="/guide?page=2">Next</a>
                </body></html>
                """;

        ParsedWebPage page = parser.parse(fetched("https://example.com/guide", html), 1);

        assertThat(page.title()).isEqualTo("Guide");
        assertThat(page.document().content()).contains("Introduction", "Useful content.")
                .doesNotContain("Ignored navigation");
        assertThat(page.nextPage()).isEqualTo(URI.create("https://example.com/guide?page=2"));
        assertThat(page.document().sourceSegments()).allSatisfy(segment -> {
            assertThat(segment.sourceUrl()).isEqualTo("https://example.com/guide");
            assertThat(segment.sourceTitle()).isEqualTo("Guide");
            assertThat(segment.webPageNumber()).isEqualTo(1);
        });
    }

    private FetchedWebPage fetched(String url, String html) {
        return new FetchedWebPage(
                URI.create(url), html.getBytes(StandardCharsets.UTF_8), "text/html; charset=UTF-8");
    }
}
