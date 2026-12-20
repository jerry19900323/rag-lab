package com.example.raglab.api;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.ModelAssignment;
import com.example.raglab.application.ModelAssignmentInput;
import com.example.raglab.application.ModelConnectionInput;
import com.example.raglab.application.ModelConnectionView;
import com.example.raglab.application.ModelProvider;
import com.example.raglab.application.ModelPurpose;
import com.example.raglab.application.ModelSettingsService;
import com.example.raglab.application.ModelUsageTypeView;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ModelSettingsController.class)
@Import(ApiExceptionHandler.class)
class ModelSettingsControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private ModelSettingsService service;

    @Test
    void rejectsNonAdmin() throws Exception {
        mockMvc.perform(get("/api/admin/model-connections")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Administrator access is required"));
    }

    @Test
    void listsSavedApiKeyForEditing() throws Exception {
        when(service.connections()).thenReturn(List.of(new ModelConnectionView(
                "id", "Main", ModelProvider.OPENAI, true, true,
                Instant.EPOCH, Instant.EPOCH, null, null, "secret-key")));

        mockMvc.perform(get("/api/admin/model-connections")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].apiKey").value("secret-key"))
                .andExpect(jsonPath("$[0].encryptedApiKey").doesNotExist());
    }

    @Test
    void createsConnectionWithCredentialInResponse() throws Exception {
        when(service.create(new ModelConnectionInput("Main", ModelProvider.OPENAI, "secret", true)))
                .thenReturn(new ModelConnectionView("id", "Main", ModelProvider.OPENAI,
                        true, true, Instant.EPOCH, Instant.EPOCH, null, null, "secret"));

        mockMvc.perform(post("/api/admin/model-connections")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Main\",\"provider\":\"OPENAI\",\"apiKey\":\"secret\",\"enabled\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.hasApiKey").value(true))
                .andExpect(jsonPath("$.apiKey").value("secret"))
                .andExpect(jsonPath("$.encryptedApiKey").doesNotExist());
    }

    @Test
    void acceptsCloudflareModelIdInCreateRequest() throws Exception {
        ModelConnectionInput input = new ModelConnectionInput("Workers AI", ModelProvider.CLOUDFLARE,
                "token", true, "account-123", null, ModelPurpose.ANSWER,
                "@cf/meta/llama-3.1-8b-instruct");
        when(service.create(input)).thenReturn(new ModelConnectionView("id", "Workers AI",
                ModelProvider.CLOUDFLARE, true, true, Instant.EPOCH, Instant.EPOCH,
                "account-123", null));

        mockMvc.perform(post("/api/admin/model-connections")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Workers AI\",\"provider\":\"CLOUDFLARE\","
                                + "\"apiKey\":\"token\",\"enabled\":true,\"accountId\":\"account-123\","
                                + "\"usageType\":\"ANSWER\",\"modelId\":\"@cf/meta/llama-3.1-8b-instruct\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountId").value("account-123"));
        org.mockito.Mockito.verify(service).create(input);
    }

    @Test
    void administratorCanDeleteConnection() throws Exception {
        mockMvc.perform(delete("/api/admin/model-connections/id")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isNoContent());
        org.mockito.Mockito.verify(service).delete("id");
    }

    @Test
    void listsUsageTypesForTheAddModelForm() throws Exception {
        when(service.usageTypes()).thenReturn(List.of(
                new ModelUsageTypeView(ModelPurpose.ROUTING, "Request routing"),
                new ModelUsageTypeView(ModelPurpose.EVIDENCE_REVIEW,
                        "Independent evidence review and factual support assessment")));

        mockMvc.perform(get("/api/admin/model-usage-types")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].usageType").value("ROUTING"))
                .andExpect(jsonPath("$[1].usageType").value("EVIDENCE_REVIEW"))
                .andExpect(jsonPath("$[1].displayName").value(
                        "Independent evidence review and factual support assessment"));
    }

    @Test
    void savesModelForOneUsage() throws Exception {
        when(service.assign(ModelPurpose.ROUTING, new ModelAssignmentInput("id", "router-model")))
                .thenReturn(new ModelAssignment(ModelPurpose.ROUTING,
                        "id", "router-model", Instant.EPOCH));

        mockMvc.perform(put("/api/admin/model-assignments/ROUTING")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"connectionId\":\"id\",\"modelId\":\"router-model\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("ROUTING"))
                .andExpect(jsonPath("$.modelId").value("router-model"));
    }

    private AuthUser user(String role) {
        return new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", role);
    }
}
