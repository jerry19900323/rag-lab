package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.json.JsonMapper;

class EvaluationDatasetServiceTest {
    private final EvaluationDatasetSettings settings = new EvaluationDatasetSettings(
            2000, 30, 4000, 12000, 20, 10000, 5_242_880);
    private final EvaluationDatasetService service = new EvaluationDatasetService(
            mock(JdbcTemplate.class), mock(UserAccountStore.class), mock(AccessPolicyService.class),
            mock(DocumentMetadataQuery.class), settings);

    @Test
    void publishesExistingChatRoutesAndImportChoicesAsMetadata() {
        EvaluationDatasetDtos.Metadata metadata = service.metadata();
        assertTrue(metadata.expectedRoutes().contains("DOCUMENT"));
        assertTrue(metadata.expectedRoutes().contains("BOTH"));
        assertEquals(java.util.List.of("ADD_ONLY", "UPSERT_BY_CASE_CODE"), metadata.importStrategies());
        assertEquals(java.util.List.of("CURRENT", "FIXED"), metadata.sourceVersionPolicies());
    }

    @Test
    void enforcesConfiguredImportBytesWithoutExternalServices() {
        service.validateUploadSize(1024);
        service.validateUploadSize(settings.maxImportBytes());
        assertThrows(IllegalArgumentException.class, () -> service.validateUploadSize(0));
        assertThrows(IllegalArgumentException.class,
                () -> service.validateUploadSize(settings.maxImportBytes() + 1));
    }

    @Test
    void rejectsUnsupportedCentralizedLimitsAtStartup() {
        assertThrows(IllegalArgumentException.class,
                () -> new EvaluationDatasetSettings(0, 30, 4000, 12000, 20, 10000, 5_242_880));
        assertThrows(IllegalArgumentException.class,
                () -> new EvaluationDatasetSettings(2000, 30, 4000, 12000, 20, 10000, 60_000_000));
    }

    @Test
    void createsFourSheetImportTemplateWithoutDatabaseAccess() throws Exception {
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(service.templateWorkbook()))) {
            assertEquals(4, workbook.getNumberOfSheets());
            assertEquals("Cases", workbook.getSheetAt(0).getSheetName());
            assertEquals("Turns", workbook.getSheetAt(1).getSheetName());
            assertEquals("ExpectedSources", workbook.getSheetAt(2).getSheetName());
            assertEquals("Instructions", workbook.getSheetAt(3).getSheetName());
            assertEquals("caseCode", workbook.getSheet("Cases").getRow(0).getCell(0).getStringCellValue());
            assertEquals("referenceFacts", workbook.getSheet("Turns").getRow(0).getCell(9).getStringCellValue());
        }
    }

    @Test
    void jsonHierarchyRoundTripsMultipleTurnsFactsAndFixedSourceShape() {
        EvaluationDatasetDtos.TurnInput first = new EvaluationDatasetDtos.TurnInput(1,
                "Context", false, null, null, null, java.util.List.of(), java.util.List.of(), java.util.List.of(),
                "Context-only turn", java.util.List.of());
        EvaluationDatasetDtos.TurnInput second = new EvaluationDatasetDtos.TurnInput(2,
                "Question", true, null, EvaluationDatasetDtos.ExpectedAnswerBehavior.PARTIAL, ChatRoute.DOCUMENT,
                java.util.List.of("required"), java.util.List.of("forbidden"),
                java.util.List.of(new EvaluationDatasetDtos.ReferenceFact("Fact", "Value", "SUPPORTED")), "",
                java.util.List.of(new EvaluationDatasetDtos.ExpectedSourceInput("doc-id", "file.xlsx",
                        EvaluationDatasetDtos.VersionPolicy.FIXED, "ingestion-id", 2)));
        EvaluationDatasetDtos.EvaluationExport source = new EvaluationDatasetDtos.EvaluationExport(1,
                new EvaluationDatasetDtos.ExportDataset("Set", "Description",
                        EvaluationDatasetDtos.ScopeMode.SPECIFIC, java.util.List.of("kb-id")),
                java.util.List.of(new EvaluationDatasetDtos.ExportCase("CASE-1", "Case", "", 
                        EvaluationDatasetDtos.Difficulty.MEDIUM, java.util.List.of("tag"), true, 4,
                        java.util.List.of(first, second))));
        JsonMapper mapper = new JsonMapper();

        EvaluationDatasetDtos.EvaluationExport restored = mapper.readValue(
                mapper.writeValueAsString(source), EvaluationDatasetDtos.EvaluationExport.class);

        assertEquals(source, restored);
        assertEquals("ingestion-id", restored.cases().get(0).turns().get(1)
                .expectedSources().get(0).ingestionId());
    }

    @Test
    void parsesWorkbookSheetsIntoOrderedTurnsAndExpectedSources() throws Exception {
        byte[] bytes;
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             var output = new java.io.ByteArrayOutputStream()) {
            var cases = workbook.createSheet("Cases");
            cases.createRow(0).createCell(0).setCellValue("caseCode");
            var caseRow = cases.createRow(1);
            caseRow.createCell(0).setCellValue("CASE-X");
            caseRow.createCell(1).setCellValue("Imported");
            caseRow.createCell(3).setCellValue("HARD");
            caseRow.createCell(4).setCellValue("[\"smoke\"]");
            var turns = workbook.createSheet("Turns");
            var turn = turns.createRow(1);
            turn.createCell(0).setCellValue("CASE-X");
            turn.createCell(1).setCellValue(1);
            turn.createCell(2).setCellValue("Question");
            turn.createCell(3).setCellValue(true);
            turn.createCell(4).setCellValue("Reference answer");
            turn.createCell(5).setCellValue("ANSWER");
            turn.createCell(6).setCellValue("DOCUMENT");
            turn.createCell(7).setCellValue("[\"must\"]");
            turn.createCell(8).setCellValue("[]");
            turn.createCell(9).setCellValue("[{\"fact\":\"F\",\"expectedValue\":\"V\",\"expectedSupport\":\"SUPPORTED\"}]");
            turn.createCell(10).setCellValue("note");
            var sources = workbook.createSheet("ExpectedSources");
            var source = sources.createRow(1);
            source.createCell(0).setCellValue("CASE-X");
            source.createCell(1).setCellValue(1);
            source.createCell(2).setCellValue("doc-id");
            source.createCell(3).setCellValue("policy.pdf");
            source.createCell(4).setCellValue("FIXED");
            source.createCell(5).setCellValue("00000000-0000-0000-0000-000000000001");
            source.createCell(6).setCellValue(0);
            workbook.createSheet("Instructions");
            workbook.write(output);
            bytes = output.toByteArray();
        }

        EvaluationDatasetDtos.ExportCase item = service.parseWorkbook(bytes).cases().get(0);
        assertEquals("CASE-X", item.caseCode());
        assertEquals("Question", item.turns().get(0).question());
        assertEquals("F", item.turns().get(0).referenceFacts().get(0).fact());
        assertEquals("00000000-0000-0000-0000-000000000001",
                item.turns().get(0).expectedSources().get(0).ingestionId());
        assertEquals(0, item.turns().get(0).expectedSources().get(0).chunkIndex());
    }

    @Test
    void createsDepartmentScopedDraftFromAuthenticatedUser() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserAccountStore users = mock(UserAccountStore.class);
        AccessPolicyService access = mock(AccessPolicyService.class);
        DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
        AuthUser actor = new AuthUser(41, "owner", "hash", "Owner", "ACTIVE", "USER", "dept-a", "INTERNAL");
        when(users.findById(41)).thenReturn(Optional.of(actor));
        ResultSet datasetRow = mock(ResultSet.class);
        when(datasetRow.getString("dataset_id")).thenReturn("dataset-id");
        when(datasetRow.getString("name")).thenReturn("Evaluation set");
        when(datasetRow.getString("description")).thenReturn("Description");
        when(datasetRow.getString("department_id")).thenReturn("dept-a");
        when(datasetRow.getLong("owner_id")).thenReturn(41L);
        when(datasetRow.getString("scope_mode")).thenReturn("NOT_REQUIRED");
        when(datasetRow.getString("status")).thenReturn("DRAFT");
        when(datasetRow.getLong("revision")).thenReturn(1L);
        when(datasetRow.getTimestamp(anyString())).thenReturn(Timestamp.from(Instant.EPOCH));
        when(jdbc.queryForObject(startsWith("SELECT dataset_id,name,description,department_id"),
                any(RowMapper.class), any(Object[].class))).thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked") RowMapper<Object> mapper = invocation.getArgument(1);
                    return mapper.mapRow(datasetRow, 0);
                });
        ResultSet counts = mock(ResultSet.class);
        when(counts.getLong("cases")).thenReturn(0L);
        when(counts.getLong("enabled")).thenReturn(0L);
        when(counts.getLong("turns")).thenReturn(0L);
        when(jdbc.queryForObject(startsWith("SELECT (SELECT COUNT(*)"), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked") RowMapper<Object> mapper = invocation.getArgument(1);
                    return mapper.mapRow(counts, 0);
                });
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(java.util.List.of());

        EvaluationDatasetService scoped = new EvaluationDatasetService(jdbc, users, access, documents, settings);
        EvaluationDatasetDtos.DatasetView created = scoped.create(41,
                new EvaluationDatasetDtos.DatasetInput("Evaluation set", "Description",
                        EvaluationDatasetDtos.ScopeMode.NOT_REQUIRED, java.util.List.of(), null));

        assertEquals("dept-a", created.institutionId());
        assertEquals(41, created.ownerId());
        assertEquals(EvaluationDatasetDtos.DatasetStatus.DRAFT, created.status());
        assertEquals(EvaluationDatasetDtos.ScopeMode.NOT_REQUIRED, created.scopeMode());
    }
}
