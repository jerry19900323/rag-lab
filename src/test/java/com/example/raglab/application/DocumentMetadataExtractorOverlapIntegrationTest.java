package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.raglab.domain.DocumentChunk;
import com.example.raglab.infrastructure.auth.ModelSecretCipher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Verifies overlap handling through the Metadata extractor without Mockito or external model calls. */
class DocumentMetadataExtractorOverlapIntegrationTest {

    @Test
    void metadataExtractionUsesDeduplicatedSampleAndKeepsTheSameParsedMetadata() {
        String source = "设备说明 Atlas\nSection: Runtime\n" + "Atlas uses Quartz Index and 湖泊处理器.\n".repeat(130);
        DocumentProcessingResult document = overlapping(source, 800, 100);
        Map<String, Object> response = Map.of(
                "title", "Atlas", "title_source", "ORIGINAL", "document_type", "TECHNICAL_DOCUMENT",
                "topics", List.of("Runtime systems"), "keywords", List.of("Quartz Index", "湖泊处理器"),
                "entities", List.of(Map.of("name", "Atlas", "type", "SYSTEM")),
                "document_subject", List.of("Atlas"));
        CapturingCompletion legacyCompletion = new CapturingCompletion(response);
        CapturingCompletion deduplicatedCompletion = new CapturingCompletion(response);

        DocumentMetadata legacy = extractor(legacyCompletion, false).extract(document);
        DocumentMetadata deduplicated = extractor(deduplicatedCompletion, true).extract(document);

        assertThat(deduplicatedCompletion.samples).hasSize(1);
        assertThat(legacyCompletion.samples).hasSize(1);
        assertThat(stripChunkHeaders(deduplicatedCompletion.samples.get(0))).isEqualTo(source);
        assertThat(deduplicatedCompletion.samples.get(0).length())
                .isEqualTo(legacyCompletion.samples.get(0).length() - 100 * (document.chunks().size() - 1));
        assertThat(deduplicated).isEqualTo(legacy);
        assertThat(deduplicated.entities()).extracting(DocumentEntity::name).containsExactly("Atlas");
        assertThat(deduplicated.documentSubjects()).containsExactly("Atlas");
        assertThat(deduplicated.keywords()).containsExactly("Quartz Index", "湖泊处理器");
    }

    private DocumentMetadataExtractor extractor(CapturingCompletion completion, boolean deduplicate) {
        TestModelStore store = new TestModelStore();
        ModelConnection connection = new ModelConnection("connection", "test", ModelProvider.OPENAI,
                null, true, Instant.EPOCH, Instant.EPOCH);
        store.connections.put(connection.connectionId(), connection);
        store.assignments.put(ModelPurpose.DOCUMENT_SUMMARY,
                new ModelAssignment(ModelPurpose.DOCUMENT_SUMMARY, connection.connectionId(), "test-model", Instant.EPOCH));
        ModelSelectionResolver resolver = new ModelSelectionResolver(store, new ModelSecretCipher(""));
        return new DocumentMetadataExtractor(resolver, completion, deduplicate);
    }

    private DocumentProcessingResult overlapping(String source, int chunkSize, int overlap) {
        List<DocumentChunk> chunks = new ArrayList<>();
        int start = 0;
        while (start < source.length()) {
            int end = Math.min(source.length(), start + chunkSize);
            String content = source.substring(start, end);
            chunks.add(new DocumentChunk(chunks.size(), start, end, content.length(), content));
            if (end == source.length()) break;
            start = end - overlap;
        }
        return new DocumentProcessingResult("policy.txt", "TEXT", source.length(), chunks.size(), chunkSize,
                overlap, chunks);
    }

    private String stripChunkHeaders(String sample) {
        return sample.replaceAll("\\n?\\[Chunk \\d+\\]\\n", "");
    }

    private static final class CapturingCompletion extends ChatCompletionClient {
        private final Map<String, Object> response;
        private final List<String> samples = new ArrayList<>();

        private CapturingCompletion(Map<String, Object> response) {
            this.response = response;
        }

        @Override
        public Map<String, Object> extractDocumentMetadata(ResolvedModel model, String sample) {
            samples.add(sample);
            return response;
        }
    }

    private static final class TestModelStore implements ModelConnectionStore {
        private final Map<String, ModelConnection> connections = new java.util.HashMap<>();
        private final Map<ModelPurpose, ModelAssignment> assignments = new java.util.HashMap<>();

        @Override public List<ModelConnection> listConnections() { return List.copyOf(connections.values()); }
        @Override public Optional<ModelConnection> findConnection(String id) { return Optional.ofNullable(connections.get(id)); }
        @Override public void saveConnection(ModelConnection connection) { connections.put(connection.connectionId(), connection); }
        @Override public void deleteConnection(String id) { connections.remove(id); }
        @Override public List<ModelAssignment> listAssignments() { return List.copyOf(assignments.values()); }
        @Override public Optional<ModelAssignment> findAssignment(ModelPurpose purpose) {
            return Optional.ofNullable(assignments.get(purpose));
        }
        @Override public void saveAssignment(ModelAssignment assignment) { assignments.put(assignment.purpose(), assignment); }
    }
}
