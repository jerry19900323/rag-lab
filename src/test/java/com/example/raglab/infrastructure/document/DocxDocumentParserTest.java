package com.example.raglab.infrastructure.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class DocxDocumentParserTest {

    private final DocumentParser parser = new DocumentParserRouter(
            java.util.List.of(new DocxDocumentParser()));

    @Test
    void shouldExtractHeadingsParagraphsAndTables() throws Exception {
        byte[] bytes;
        try (var document = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            var heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("Deployment");
            document.createParagraph().createRun().setText("Run the service safely.");
            var table = document.createTable(1, 2);
            table.getRow(0).getCell(0).setText("Port");
            table.getRow(0).getCell(1).setText("8080");
            document.write(output);
            bytes = output.toByteArray();
        }

        ParsedDocument result = parser.parse(new MockMultipartFile(
                "file", "guide.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", bytes));

        assertThat(result.documentType()).isEqualTo("WORD");
        assertThat(result.content()).contains("Deployment", "Run the service safely.", "Port\t8080");
        assertThat(result.sourceSegments()).extracting(SourceSegment::elementType)
                .containsExactly("HEADING", "PARAGRAPH", "TABLE");
        assertThat(result.sourceSegments().get(1).sectionTitle()).isEqualTo("Deployment");
    }
}
