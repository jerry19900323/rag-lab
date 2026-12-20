package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DocumentQueryServiceTest {

    private final DocumentMetadataQuery metadataQuery = mock(DocumentMetadataQuery.class);
    private final DocumentQueryService service = new DocumentQueryService(metadataQuery);

    @Test
    void shouldReturnDocumentPageWithTotals() {
        when(metadataQuery.findDocuments(1, 20, null)).thenReturn(List.of(document()));
        when(metadataQuery.countDocuments(null)).thenReturn(41L);

        PagedResult<DocumentSummary> result = service.listDocuments(1, 20, null);

        assertThat(result.items()).hasSize(1);
        assertThat(result.page()).isEqualTo(1);
        assertThat(result.totalElements()).isEqualTo(41);
        assertThat(result.totalPages()).isEqualTo(3);
    }

    @Test
    void shouldRejectOversizedPage() {
        assertThatThrownBy(() -> service.listDocuments(0, 101, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("size must be between 1 and 100");
    }

    @Test
    void shouldTrimDocumentSearchKeyword() {
        when(metadataQuery.findDocuments(0, 20, "handbook")).thenReturn(List.of(document()));
        when(metadataQuery.countDocuments("handbook")).thenReturn(1L);

        PagedResult<DocumentSummary> result = service.listDocuments(0, 20, "  handbook  ");

        assertThat(result.totalElements()).isEqualTo(1);
        verify(metadataQuery).findDocuments(0, 20, "handbook");
        verify(metadataQuery).countDocuments("handbook");
    }

    @Test
    void shouldRestrictReplacementSearchToMaintainableBases() {
        AccessPolicyService access = mock(AccessPolicyService.class);
        KnowledgeBaseService bases = mock(KnowledgeBaseService.class);
        DocumentQueryService scoped = new DocumentQueryService(metadataQuery, bases, access);
        when(access.maintainableBaseIds(7)).thenReturn(List.of("base-1"));
        when(metadataQuery.findDocumentsInBases(0, 20, "notes", List.of("base-1")))
                .thenReturn(List.of(document()));
        when(metadataQuery.countDocumentsInBases("notes", List.of("base-1"))).thenReturn(1L);

        PagedResult<DocumentSummary> result = scoped.findReplacementTargets(0, 20, " notes ", null, 7);

        assertThat(result.items()).hasSize(1);
        verify(metadataQuery).findDocumentsInBases(0, 20, "notes", List.of("base-1"));
    }

    @Test
    void shouldReportMissingDocument() {
        when(metadataQuery.findDocument("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getDocument("missing"))
                .isInstanceOf(DocumentNotFoundException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void shouldRequireDocumentBeforeReturningIngestionHistory() {
        when(metadataQuery.findDocument("doc-001")).thenReturn(Optional.of(document()));
        when(metadataQuery.findIngestions("doc-001", 0, 20)).thenReturn(List.of());
        when(metadataQuery.countIngestions("doc-001")).thenReturn(0L);

        service.listIngestions("doc-001", 0, 20);

        verify(metadataQuery).findIngestions("doc-001", 0, 20);
    }

    private DocumentSummary document() {
        return new DocumentSummary(
                "doc-001", "notes.txt", "TEXT", "hash", 100, 1,
                "batch-001", "COMPLETED", Instant.EPOCH, Instant.EPOCH);
    }
}
