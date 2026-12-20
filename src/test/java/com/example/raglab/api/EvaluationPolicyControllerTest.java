package com.example.raglab.api;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.EvaluationEngine;
import com.example.raglab.application.EvaluationPolicyService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(EvaluationPolicyController.class)
@Import(ApiExceptionHandler.class)
class EvaluationPolicyControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean EvaluationPolicyService service;
    @MockitoBean EvaluationEngine engine;
    @MockitoBean EvaluationDatasetService datasets;

    @Test void listsTemplatesWithoutExecutingEvaluators() throws Exception {
        when(service.templates()).thenReturn(List.of(new EvaluationPolicyService.Template("QUICK_REGRESSION","Quick","starter","RULE_ONLY",List.of())));
        mvc.perform(get("/api/evaluation-policies/templates"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].code").value("QUICK_REGRESSION"));
    }

    @Test void exposesRegisteredEvaluatorCapabilityCatalog() throws Exception {
        when(service.evaluators()).thenReturn(List.of(new EvaluationEngine.EvaluatorDescriptor("RULE_BASED","RULE","RULE_BASED_V1",List.of("ROUTE_MATCH"),List.of("actualAnswer"),java.util.Map.of(),false,null,true,null)));
        mvc.perform(get("/api/evaluation-policies/capabilities/evaluators"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].code").value("RULE_BASED"))
                .andExpect(jsonPath("$[0].implemented").value(true));
    }
}
