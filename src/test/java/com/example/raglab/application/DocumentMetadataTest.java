package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.raglab.domain.SourceReference;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DocumentMetadataTest {

    @Test
    void keepsOnlyCurrentChunkTopicsKeywordsAndEntities() {
        DocumentMetadata metadata = new DocumentMetadata("Payments architecture",
                List.of("payments", "reconciliation"), List.of("Redis", "Kafka"),
                Map.of("company_name", "Acme", "project_name", "Ledger"));

        Map<String, Object> chunk = metadata.chunkValues(
                "The Ledger service uses Redis for idempotency.",
                List.of(new SourceReference(4, null, null, "Cache strategy", "paragraph")));

        assertThat(chunk.get("keywords")).isEqualTo(List.of("Redis"));
        assertThat(chunk.get("sectionPath")).isEqualTo(List.of("Cache strategy"));
        assertThat(chunk.get("attributes")).isEqualTo(Map.of("project_name", "Ledger"));
        assertThat(chunk.toString()).doesNotContain("Acme", "Kafka", "reconciliation");
    }

    @Test
    void onlyConfiguredFieldsCanBeUsedAsFilters() {
        MetadataFieldRegistry registry = new MetadataFieldRegistry("title,project_name");

        assertThat(registry.validateFilters(Map.of("project_name", "Ledger", "owner_id", "7",
                "unconfigured", "value"))).containsExactly(Map.entry("project_name", "Ledger"));
    }

    @Test
    void exposesExplicitDocumentEntityNamesAsGenericExactFilterValues() {
        DocumentMetadata metadata = new DocumentMetadata("Platform report", "ORIGINAL", "ARTICLE", List.of(),
                List.of("event processing"), List.of("Kafka"),
                List.of(new DocumentEntity("Aurora Platform", "SYSTEM", "subject",
                        List.of("Aurora"), "The report names Aurora Platform.", 0)),
                List.of("Aurora Platform"), List.of(), List.of(), List.of(), Map.of(), "COMPLETE");

        assertThat(metadata.filterValues(MetadataFieldRegistry.defaults()))
                .containsEntry("entity_names", List.of("Aurora Platform", "Aurora"));
    }

    @Test
    void emptyMetadataRemainsValidAndCarriesNoBusinessFields() {
        assertThat(DocumentMetadata.empty().isEmpty()).isTrue();
        assertThat(DocumentMetadata.empty().toMap()).isEmpty();
    }
}
