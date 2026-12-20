package com.example.raglab.infrastructure.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class XlsxDocumentParserTest {

    private final DocumentParser parser = new DocumentParserRouter(
            java.util.List.of(new XlsxDocumentParser()));

    @Test
    void shouldExtractFormattedRowsAndSheetNames() throws Exception {
        byte[] bytes;
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Inventory");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("Item");
            header.createCell(1).setCellValue("Count");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("Server");
            row.createCell(1).setCellValue(3);
            workbook.write(output);
            bytes = output.toByteArray();
        }

        ParsedDocument result = parser.parse(new MockMultipartFile(
                "file", "inventory.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes));

        assertThat(result.documentType()).isEqualTo("EXCEL");
        assertThat(result.content()).isEqualTo("Item\tCount\nServer\t3");
        assertThat(result.sourceSegments()).extracting(SourceSegment::sheetName)
                .containsExactly("Inventory", "Inventory");
    }
}
