package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DocumentScopeServiceTest {
    private final KnowledgeBaseService bases = mock(KnowledgeBaseService.class);
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final DocumentScopeService service = new DocumentScopeService(bases, documents);

    @Test
    void absentAndExplicitEmptyScopesStayDifferent() {
        assertThat(service.resolve(null, null, null)).isNull();
        assertThat(service.resolve(null, null, List.of())).isEmpty();
    }

    @Test
    void documentAndBaseMustIntersect() {
        when(bases.documentIds("base")).thenReturn(List.of("a"));
        when(documents.findDocument("b")).thenReturn(Optional.of(document("b")));
        assertThatThrownBy(() -> service.resolve("base", null, List.of("b")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside");
    }

    @Test
    void selectedDocumentMustExist() {
        assertThatThrownBy(() -> service.resolve(null, "missing", null))
                .isInstanceOf(DocumentNotFoundException.class);
    }

    @Test
    void selectedBaseLimitsDocuments() {
        when(bases.documentIds("base")).thenReturn(List.of("a", "b"));
        assertThat(service.resolve("base", null, null)).containsExactly("a", "b");
    }

    @Test
    void selectedBaseAndDocumentListKeepOnlyRequestedDocuments() {
        when(bases.documentIds("base")).thenReturn(List.of("a", "b"));
        when(documents.findDocument("a")).thenReturn(Optional.of(document("a")));
        assertThat(service.resolve("base", null, List.of("a"))).containsExactly("a");
        assertThat(service.resolve("base", "a", List.of("a"))).containsExactly("a");
    }

    private DocumentSummary document(String id) {
        return new DocumentSummary(id, "file.txt", "TEXT", "hash", 1, 1,
                "ing", "COMPLETED", java.time.Instant.EPOCH, java.time.Instant.EPOCH);
    }
}
