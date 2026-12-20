package com.example.raglab.infrastructure.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class PdfDocumentParserTest {

    private final DocumentParser parser = new DocumentParserRouter(
            java.util.List.of(new PdfDocumentParser()));

    @Test
    void shouldExtractTextAndPageNumbers() throws Exception {
        byte[] bytes;
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            addPage(document, "First page");
            addPage(document, "Second page");
            document.save(output);
            bytes = output.toByteArray();
        }

        ParsedDocument result = parser.parse(new MockMultipartFile(
                "file", "manual.pdf", "application/pdf", bytes));

        assertThat(result.documentType()).isEqualTo("PDF");
        assertThat(result.content()).contains("First page", "Second page");
        assertThat(result.sourceSegments()).extracting(SourceSegment::pageNumber).containsExactly(1, 2);
    }

    @Test
    void shouldExplainThatImageOnlyPdfNeedsOcr() throws Exception {
        byte[] bytes;
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(output);
            bytes = output.toByteArray();
        }

        var file = new MockMultipartFile("file", "scan.pdf", "application/pdf", bytes);
        assertThatThrownBy(() -> parser.parse(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require OCR");
    }

    private void addPage(PDDocument document, String text) throws Exception {
        PDPage page = new PDPage();
        document.addPage(page);
        try (var stream = new PDPageContentStream(document, page)) {
            stream.beginText();
            stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
            stream.newLineAtOffset(72, 720);
            stream.showText(text);
            stream.endText();
        }
    }
}
