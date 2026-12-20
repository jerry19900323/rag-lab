package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetInput;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetStats;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetStatus;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetView;
import com.example.raglab.application.EvaluationDatasetDtos.CaseInput;
import com.example.raglab.application.EvaluationDatasetDtos.CaseView;
import com.example.raglab.application.EvaluationDatasetDtos.Difficulty;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedAnswerBehavior;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceInput;
import com.example.raglab.application.EvaluationDatasetDtos.ReferenceFact;
import com.example.raglab.application.EvaluationDatasetDtos.TurnInput;
import com.example.raglab.application.EvaluationDatasetDtos.VersionPolicy;
import com.example.raglab.application.EvaluationDatasetDtos.ImportPreview;
import com.example.raglab.application.EvaluationDatasetDtos.ImportResult;
import com.example.raglab.application.EvaluationDatasetDtos.ImportStrategy;
import com.example.raglab.application.EvaluationDatasetDtos.Metadata;
import com.example.raglab.application.EvaluationDatasetDtos.ScopeMode;
import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(EvaluationDatasetController.class)
@Import(ApiExceptionHandler.class)
class EvaluationDatasetControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private EvaluationDatasetService service;

    @Test
    void exposesFormMetadataFromBackendEnums() throws Exception {
        when(service.metadata()).thenReturn(new Metadata(List.of("DRAFT", "ACTIVE", "ARCHIVED"),
                List.of("UNRESTRICTED", "SPECIFIC", "NOT_REQUIRED"), List.of("EASY", "MEDIUM", "HARD"),
                List.of("ANSWER", "REFUSE", "PARTIAL", "CLARIFY"),
                List.of("GENERAL", "HISTORY", "DOCUMENT", "BOTH", "UNCERTAIN"),
                List.of("CURRENT", "FIXED"), List.of("ADD_ONLY", "UPSERT_BY_CASE_CODE"),
                List.of("sortOrder", "updatedAt", "caseCode")));

        mvc.perform(get("/api/evaluation-datasets/metadata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expectedRoutes[2]").value("DOCUMENT"))
                .andExpect(jsonPath("$.sourceVersionPolicies[1]").value("FIXED"))
                .andExpect(jsonPath("$.importStrategies[1]").value("UPSERT_BY_CASE_CODE"));
    }

    @Test
    void createsDraftUsingAuthenticatedUserIdentity() throws Exception {
        DatasetInput input = new DatasetInput("Regression set", "Description", ScopeMode.NOT_REQUIRED,
                List.of(), null);
        when(service.create(41L, input)).thenReturn(dataset());

        mvc.perform(post("/api/evaluation-datasets")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Regression set\",\"description\":\"Description\","
                                + "\"scopeMode\":\"NOT_REQUIRED\",\"knowledgeBaseIds\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("dataset-1"))
                .andExpect(jsonPath("$.ownerId").value(41))
                .andExpect(jsonPath("$.status").value("DRAFT"));
        verify(service).create(41L, input);
    }

    @Test
    void delegatesListFiltersAndReturnsSharedPageShape() throws Exception {
        when(service.list(41L, 1, 10, "regression", DatasetStatus.DRAFT, "kb-1", null, "name"))
                .thenReturn(PagedResult.of(List.of(dataset()), 1, 10, 1));

        mvc.perform(get("/api/evaluation-datasets")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user())
                        .param("page", "1").param("size", "10").param("query", "regression")
                        .param("status", "DRAFT").param("knowledgeBaseId", "kb-1").param("sort", "name"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[0].revision").value(1));
    }

    @Test
    void validatesJsonImportWithoutCommittingAndUsesAuthenticatedOwner() throws Exception {
        String payload = "{\"schemaVersion\":1,\"dataset\":{},\"cases\":[]}";
        when(service.previewJson(41L, "dataset-1", payload, ImportStrategy.ADD_ONLY))
                .thenReturn(new ImportPreview(1, 0, 0, 0, 0, 0, 0, List.of(), List.of()));
        MockMultipartFile file = new MockMultipartFile("file", "set.json", "application/json",
                payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        mvc.perform(multipart("/api/evaluation-datasets/dataset-1/imports/validate")
                        .file(file).param("strategy", "ADD_ONLY")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.errorCount").value(0));
        verify(service).validateUploadSize(file.getSize());
        verify(service).previewJson(41L, "dataset-1", payload, ImportStrategy.ADD_ONLY);
    }

    @Test
    void acceptsNestedMultiTurnCaseAndPreservesContextOnlyTurn() throws Exception {
        CaseInput input = new CaseInput("CASE-002", "Conversation", "", Difficulty.HARD,
                List.of("multi-turn"), true, 3, List.of(
                new TurnInput(1, "Remember this user-provided detail.", false, null, null, null,
                        List.of(), List.of(), List.of(), "Context only", List.of()),
                new TurnInput(2, "What does the document state?", true, "Reference", ExpectedAnswerBehavior.ANSWER,
                        com.example.raglab.application.ChatRoute.DOCUMENT, List.of("reference"), List.of(),
                        List.of(new ReferenceFact("Target fact", "Expected value", "SUPPORTED")), "",
                        List.of(new ExpectedSourceInput("doc-1", null, VersionPolicy.CURRENT, null, null)))), 1L);
        CaseView result = new CaseView("case-2", "dataset-1", "CASE-002", "Conversation", "", Difficulty.HARD,
                List.of("multi-turn"), true, 3, true, ExpectedAnswerBehavior.ANSWER, List.of(), Instant.EPOCH, Instant.EPOCH);
        when(service.saveCase(eq(41L), eq("dataset-1"), eq(null), any(CaseInput.class))).thenReturn(result);

        mvc.perform(post("/api/evaluation-datasets/dataset-1/cases")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"caseCode\":\"CASE-002\",\"name\":\"Conversation\",\"description\":\"\","
                                + "\"difficulty\":\"HARD\",\"tags\":[\"multi-turn\"],\"enabled\":true,"
                                + "\"sortOrder\":3,\"expectedRevision\":1,\"turns\":["
                                + "{\"turnIndex\":1,\"question\":\"Remember this user-provided detail.\","
                                + "\"evaluationEnabled\":false,\"notes\":\"Context only\",\"expectedSources\":[]},"
                                + "{\"turnIndex\":2,\"question\":\"What does the document state?\","
                                + "\"evaluationEnabled\":true,\"referenceAnswer\":\"Reference\","
                                + "\"expectedAnswerBehavior\":\"ANSWER\",\"expectedRoute\":\"DOCUMENT\","
                                + "\"requiredKeywords\":[\"reference\"],\"forbiddenKeywords\":[],"
                                + "\"referenceFacts\":[{\"fact\":\"Target fact\",\"expectedValue\":\"Expected value\","
                                + "\"expectedSupport\":\"SUPPORTED\"}],\"expectedSources\":[{"
                                + "\"documentId\":\"doc-1\",\"versionPolicy\":\"CURRENT\"}]}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.multiTurn").value(true))
                .andExpect(jsonPath("$.turns").isArray());
        org.mockito.ArgumentCaptor<CaseInput> captured = org.mockito.ArgumentCaptor.forClass(CaseInput.class);
        verify(service).saveCase(eq(41L), eq("dataset-1"), eq(null), captured.capture());
        org.junit.jupiter.api.Assertions.assertEquals(2, captured.getValue().turns().size());
        org.junit.jupiter.api.Assertions.assertFalse(captured.getValue().turns().get(0).evaluationEnabled());
        org.junit.jupiter.api.Assertions.assertEquals("Target fact",
                captured.getValue().turns().get(1).referenceFacts().get(0).fact());
        org.junit.jupiter.api.Assertions.assertEquals("doc-1",
                captured.getValue().turns().get(1).expectedSources().get(0).documentId());
    }

    @Test
    void downloadsWorkbookTemplateAsXlsx() throws Exception {
        when(service.templateWorkbook()).thenReturn(new byte[] {1, 2, 3});
        mvc.perform(get("/api/evaluation-datasets/template"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .andExpect(content().bytes(new byte[] {1, 2, 3}));
    }

    @Test
    void commitsImportAgainstTheRevisionReturnedByPreview() throws Exception {
        String payload = "{\"schemaVersion\":1,\"dataset\":{},\"cases\":[]}";
        when(service.importJson(41L, "dataset-1", payload, ImportStrategy.UPSERT_BY_CASE_CODE, 7L))
                .thenReturn(new ImportResult(1, 0, 8));
        MockMultipartFile file = new MockMultipartFile("file", "set.json", "application/json",
                payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        mvc.perform(multipart("/api/evaluation-datasets/dataset-1/imports")
                        .file(file).param("strategy", "UPSERT_BY_CASE_CODE").param("expectedRevision", "7")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value(8));
        verify(service).importJson(41L, "dataset-1", payload, ImportStrategy.UPSERT_BY_CASE_CODE, 7L);
    }

    @Test
    void datasetDeleteRequiresOptimisticRevision() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                        "/api/evaluation-datasets/dataset-1").param("expectedRevision", "5")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk());
        verify(service).delete(41L, "dataset-1", 5L);
    }

    @Test
    void reportsDatasetStatsThroughScopedService() throws Exception {
        when(service.stats(41L, "dataset-1")).thenReturn(new DatasetStats(3, 2, 5, 3, 2, 1));
        mvc.perform(get("/api/evaluation-datasets/dataset-1/stats")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.caseCount").value(3))
                .andExpect(jsonPath("$.unavailableSourceCount").value(1));
    }

    private AuthUser user() {
        return new AuthUser(41, "owner", "hash", "Owner", "ACTIVE", "USER", "dept-1", "INTERNAL");
    }

    private DatasetView dataset() {
        return new DatasetView("dataset-1", "Regression set", "Description", "dept-1", 41,
                ScopeMode.NOT_REQUIRED, DatasetStatus.DRAFT, 1, List.of(), 0, 0, 0,
                Instant.EPOCH, Instant.EPOCH);
    }
}
