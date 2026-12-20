package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class DocumentKnowledgeBaseServiceTest {
    private static final String SOURCE = "11111111-1111-4111-8111-111111111111";
    private static final String TARGET = "22222222-2222-4222-8222-222222222222";
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final KnowledgeBaseService bases = mock(KnowledgeBaseService.class);
    private final AccessPolicyService access = mock(AccessPolicyService.class);
    private final DocumentIndexLock lock = mock(DocumentIndexLock.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DocumentKnowledgeBaseService service = new DocumentKnowledgeBaseService(
            documents, bases, access, lock, jdbc);

    @Test
    void movesOnlyTheMysqlBindingAfterBothPermissionChecks() {
        when(lock.acquire("doc-1")).thenReturn(() -> {});
        when(documents.findDocument("doc-1"))
                .thenReturn(Optional.of(document(SOURCE)), Optional.of(document(TARGET)));
        when(bases.require(TARGET)).thenReturn(TARGET);
        when(jdbc.update(eq("UPDATE rag_documents SET knowledge_base_id = ?, updated_at = ? "
                + "WHERE document_id = ? AND knowledge_base_id = ?"), eq(TARGET),
                any(Timestamp.class), eq("doc-1"), eq(SOURCE))).thenReturn(1);

        DocumentSummary updated = service.move("doc-1", TARGET, 7);

        assertThat(updated.knowledgeBaseId()).isEqualTo(TARGET);
        verify(access).requireMaintainBase(7, SOURCE);
        verify(access).requireMaintainBase(7, TARGET);
    }

    @Test
    void rejectsMoveWithoutSourcePermission() {
        when(lock.acquire("doc-1")).thenReturn(() -> {});
        when(documents.findDocument("doc-1")).thenReturn(Optional.of(document(SOURCE)));
        org.mockito.Mockito.doThrow(new AccessDeniedException()).when(access)
                .requireMaintainBase(7, SOURCE);

        assertThatThrownBy(() -> service.move("doc-1", TARGET, 7))
                .isInstanceOf(AccessDeniedException.class);
        verify(jdbc, never()).update(any(String.class), any(), any(), any(), any());
    }

    @Test
    void rejectsMoveWithoutTargetPermission() {
        when(lock.acquire("doc-1")).thenReturn(() -> {});
        when(documents.findDocument("doc-1")).thenReturn(Optional.of(document(SOURCE)));
        when(bases.require(TARGET)).thenReturn(TARGET);
        org.mockito.Mockito.doThrow(new AccessDeniedException()).when(access)
                .requireMaintainBase(7, TARGET);

        assertThatThrownBy(() -> service.move("doc-1", TARGET, 7))
                .isInstanceOf(AccessDeniedException.class);
        verify(jdbc, never()).update(any(String.class), any(), any(), any(), any());
    }

    @Test
    void rejectsConcurrentBindingChange() {
        when(lock.acquire("doc-1")).thenReturn(() -> {});
        when(documents.findDocument("doc-1")).thenReturn(Optional.of(document(SOURCE)));
        when(bases.require(TARGET)).thenReturn(TARGET);

        assertThatThrownBy(() -> service.move("doc-1", TARGET, 7))
                .isInstanceOf(ManagementConflictException.class)
                .hasMessageContaining("Refresh and retry");
    }

    private DocumentSummary document(String baseId) {
        return new DocumentSummary("doc-1", "manual.pdf", "PDF", "hash", 100, 2,
                "ing-1", "COMPLETED", Instant.EPOCH, Instant.EPOCH, "summary", null, null, baseId);
    }
}
