package com.example.raglab;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.example.raglab.infrastructure.jdbc.DocumentGenerationCleanupJob;
import com.example.raglab.application.DocumentIndexJobService;
import com.example.raglab.api.EvaluationAnalyticsController;
import com.example.raglab.api.EvaluationCaseDraftController;
import com.example.raglab.api.EvaluationDatasetController;
import com.example.raglab.api.EvaluationGenerationController;
import com.example.raglab.api.EvaluationPolicyController;
import com.example.raglab.api.EvaluationReviewQueueController;
import com.example.raglab.api.EvaluationTaskController;
import com.example.raglab.api.ModelSettingsController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "rag.elasticsearch.initialize-index=false",
        "spring.flyway.enabled=false",
        "ADMIN_PASSWORD="
})
class RagLabApplicationTests {
    @Autowired private RequestMappingHandlerMapping handlerMapping;
    @MockitoBean private JdbcTemplate jdbcTemplate;
    @MockitoBean private DocumentGenerationCleanupJob documentGenerationCleanupJob;
    @MockitoBean private DocumentIndexJobService documentIndexJobService;

    /** Verifies that the complete Spring application context can start. */
    @Test
    void contextLoads() {
    }

    @Test
    void applicationScansEveryEvaluationAndModelConfigurationRoute() throws Exception {
        Map<String, Object> contract = new JsonMapper().readValue(
                Files.readString(Path.of("evaluation-api-contract.json")),
                new TypeReference<Map<String, Object>>() {});
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> endpoints = (List<Map<String, Object>>) contract.get("endpoints");
        Set<String> expected = new HashSet<>();
        for (Map<String, Object> endpoint : endpoints)
            expected.add(endpoint.get("method") + " " + endpoint.get("path"));

        Set<Class<?>> audited = Set.of(EvaluationDatasetController.class, EvaluationTaskController.class,
                EvaluationPolicyController.class, EvaluationAnalyticsController.class,
                EvaluationCaseDraftController.class, EvaluationGenerationController.class,
                EvaluationReviewQueueController.class, ModelSettingsController.class);
        Set<String> actual = new HashSet<>();
        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            if (!audited.contains(handler.getBeanType())) return;
            for (RequestMethod method : info.getMethodsCondition().getMethods())
                for (String path : info.getPatternValues()) actual.add(method.name() + " " + path);
        });
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }
}

