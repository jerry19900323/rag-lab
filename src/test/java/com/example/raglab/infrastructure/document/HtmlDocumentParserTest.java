package com.example.raglab.infrastructure.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class HtmlDocumentParserTest {

    private final DocumentParser parser = new DocumentParserRouter(
            java.util.List.of(new HtmlDocumentParser()));

    @Test
    void shouldExtractReadableBlocksAndDiscardNavigation() {
        String html = """
                <html><body>
                  <nav>Skip navigation</nav>
                  <h1>Operations</h1>
                  <p>Start the service.</p>
                  <table><tr><th>Port</th><td>8080</td></tr></table>
                  <script>secret()</script>
                </body></html>
                """;

        ParsedDocument result = parser.parse(new MockMultipartFile(
                "file", "guide.html", "text/html", html.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.documentType()).isEqualTo("HTML");
        assertThat(result.content()).contains("Operations", "Start the service.", "Port\t8080")
                .doesNotContain("Skip navigation", "secret");
        assertThat(result.sourceSegments()).extracting(SourceSegment::elementType)
                .containsExactly("HEADING", "HTML_BLOCK", "TABLE_ROW");
        assertThat(result.sourceSegments().get(1).sectionTitle()).isEqualTo("Operations");
    }
}
