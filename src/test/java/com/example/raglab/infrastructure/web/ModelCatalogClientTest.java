package com.example.raglab.infrastructure.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.raglab.application.ModelProvider;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModelCatalogClientTest {

    private final ModelCatalogClient client = new ModelCatalogClient();

    @Test
    void readsOpenAiCompatibleCatalog() {
        var models = client.parseModels(ModelProvider.DEEPSEEK,
                Map.of("data", List.of(Map.of("id", "deepseek-flash"))));
        assertThat(models).extracting("modelId").containsExactly("deepseek-flash");
    }

    @Test
    void normalizesGeminiNamesForUseAsModelIds() {
        var models = client.parseModels(ModelProvider.GEMINI,
                Map.of("models", List.of(Map.of("name", "models/gemini-embedding-001",
                        "displayName", "Gemini Embedding"))));
        assertThat(models.get(0).modelId()).isEqualTo("gemini-embedding-001");
        assertThat(models.get(0).displayName()).isEqualTo("Gemini Embedding");
    }

    @Test
    void readsLocallyInstalledOllamaModels() {
        var models = client.parseModels(ModelProvider.OLLAMA,
                Map.of("models", List.of(Map.of("name", "nomic-embed-text:latest"))));
        assertThat(models.get(0).modelId()).isEqualTo("nomic-embed-text:latest");
    }

    @Test
    void readsCloudflareWorkersAiModelSearch() {
        var models = client.parseModels(ModelProvider.CLOUDFLARE,
                Map.of("result", List.of(Map.of("name", "@cf/meta/llama-3.1-8b-instruct"))));
        assertThat(models.get(0).modelId()).isEqualTo("@cf/meta/llama-3.1-8b-instruct");
    }
}
