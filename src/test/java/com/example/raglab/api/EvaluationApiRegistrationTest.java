package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationAnalyticsService;
import com.example.raglab.application.EvaluationCaseDraftService;
import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.EvaluationEngine;
import com.example.raglab.application.EvaluationGenerationService;
import com.example.raglab.application.EvaluationPolicyService;
import com.example.raglab.application.EvaluationReviewQueueService;
import com.example.raglab.application.EvaluationTaskService;
import com.example.raglab.application.ModelSettingsService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@WebMvcTest(controllers = {EvaluationDatasetController.class, EvaluationTaskController.class,
        EvaluationPolicyController.class, EvaluationAnalyticsController.class,
        EvaluationCaseDraftController.class, EvaluationGenerationController.class,
        EvaluationReviewQueueController.class, ModelSettingsController.class})
@Import(ApiExceptionHandler.class)
class EvaluationApiRegistrationTest {
    private static final AuthUser USER = new AuthUser(41L, "tester", "", "Tester", "ACTIVE", "USER",
            "dept-1", "INTERNAL");
    private static final AuthUser ADMIN = new AuthUser(42L, "admin", "", "Admin", "ACTIVE", "ADMIN",
            "dept-1", "INTERNAL");

    @Autowired private MockMvc mvc;
    @Autowired private RequestMappingHandlerMapping handlerMapping;
    @MockitoBean private EvaluationDatasetService datasets;
    @MockitoBean private EvaluationTaskService tasks;
    @MockitoBean private EvaluationPolicyService policies;
    @MockitoBean private EvaluationEngine engine;
    @MockitoBean private EvaluationAnalyticsService analytics;
    @MockitoBean private EvaluationCaseDraftService drafts;
    @MockitoBean private EvaluationGenerationService generation;
    @MockitoBean private EvaluationReviewQueueService reviewQueue;
    @MockitoBean private ModelSettingsService models;

    @Test
    void registeredMethodAndPathSetMatchesGeneratedContract() throws Exception {
        Map<String, Object> contract = new JsonMapper().readValue(
                Files.readString(Path.of("evaluation-api-contract.json")),
                new TypeReference<Map<String, Object>>() {});
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> endpoints = (List<Map<String, Object>>) contract.get("endpoints");
        Set<String> expected = new HashSet<>();
        for (Map<String, Object> endpoint : endpoints)
            expected.add(endpoint.get("method") + " " + endpoint.get("path"));

        Set<String> actual = new HashSet<>();
        Set<Class<?>> audited = Set.of(EvaluationDatasetController.class, EvaluationTaskController.class,
                EvaluationPolicyController.class, EvaluationAnalyticsController.class,
                EvaluationCaseDraftController.class, EvaluationGenerationController.class,
                EvaluationReviewQueueController.class, ModelSettingsController.class);
        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            if (!audited.contains(handler.getBeanType())) return;
            for (RequestMethod method : info.getMethodsCondition().getMethods())
                for (String path : info.getPatternValues()) actual.add(method.name() + " " + path);
        });

        assertThat(contract.get("endpointCount")).isEqualTo(expected.size());
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void authenticatedListRoutesReturnEmptyPagesWhenBusinessRowsDoNotExist() throws Exception {
        when(datasets.list(eq(41L), eq(0), eq(20), isNull(), isNull(), isNull(), isNull(), eq("updatedAt")))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));
        when(tasks.list(eq(41L), eq(0), eq(20), isNull(), isNull()))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));
        when(policies.list(eq(41L), eq(0), eq(20), isNull(), isNull()))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));
        when(analytics.listComparisons(41L, 0, 20))
                .thenReturn(Map.of("page", 0, "size", 20, "totalElements", 0, "items", List.of()));
        when(drafts.list(41L, "dataset-1", 0, 20, null, null))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));
        when(drafts.search(eq(41L),any(),eq(0),eq(20)))
                .thenReturn(PagedResult.of(List.of(),0,20,0));
        when(generation.list(41L, 0, 20, null)).thenReturn(PagedResult.of(List.of(), 0, 20, 0));

        mvc.perform(get("/api/evaluation-datasets").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-tasks").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-policies").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-analytics/comparisons")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-case-drafts").param("datasetId", "dataset-1")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-case-drafts/search").param("datasetIds","dataset-1","dataset-2")
                        .param("reviewStatus","PENDING_REVIEW").param("sort","createdAt").param("direction","ASC")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-generation/tasks")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));

        when(reviewQueue.list(eq(41L), any(), eq(0), eq(20), eq("createdAt")))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));
        when(reviewQueue.stats(eq(41L), any())).thenReturn(Map.of(
                "total", 0L, "pending", 0L, "reviewed", 0L, "passed", 0L, "failed", 0L));
        mvc.perform(get("/api/evaluation-reviews")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/evaluation-reviews/stats")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, USER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.pending").value(0));

        when(models.usageTypes()).thenReturn(List.of());
        when(models.assignments()).thenReturn(List.of());
        mvc.perform(get("/api/admin/model-usage-types")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/admin/model-assignments")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }
}
