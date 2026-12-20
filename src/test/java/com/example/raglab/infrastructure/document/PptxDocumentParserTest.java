package com.example.raglab.infrastructure.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class PptxDocumentParserTest {

    private final DocumentParser parser = new DocumentParserRouter(
            java.util.List.of(new PptxDocumentParser()));

    @Test
    void shouldExtractTextAndSlideNumbers() throws Exception {
        byte[] bytes;
        try (var presentation = new XMLSlideShow(); var output = new ByteArrayOutputStream()) {
            presentation.createSlide().createTextBox().setText("Architecture");
            presentation.createSlide().createTextBox().setText("Deployment");
            presentation.write(output);
            bytes = output.toByteArray();
        }

        ParsedDocument result = parser.parse(new MockMultipartFile(
                "file", "overview.pptx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation", bytes));

        assertThat(result.documentType()).isEqualTo("POWERPOINT");
        assertThat(result.content()).contains("Architecture", "Deployment");
        assertThat(result.sourceSegments()).extracting(SourceSegment::slideNumber).containsExactly(1, 2);
    }
}
