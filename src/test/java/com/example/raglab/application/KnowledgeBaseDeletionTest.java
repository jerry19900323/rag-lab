package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class KnowledgeBaseDeletionTest {
    private static final String BASE_ID = "11111111-1111-4111-8111-111111111111";
    @Mock JdbcTemplate jdbc;

    @Test
    void deletesEmptyNonDefaultBase() {
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_knowledge_bases"),
                eq(Integer.class), eq(BASE_ID))).thenReturn(1);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_documents"),
                eq(Integer.class), eq(BASE_ID))).thenReturn(0);
        when(jdbc.update("DELETE FROM rag_knowledge_bases WHERE knowledge_base_id = ?", BASE_ID))
                .thenReturn(1);

        new KnowledgeBaseService(jdbc).delete(BASE_ID);

        verify(jdbc).update("DELETE FROM rag_knowledge_bases WHERE knowledge_base_id = ?", BASE_ID);
    }

    @Test
    void refusesBaseContainingDocuments() {
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_knowledge_bases"),
                eq(Integer.class), eq(BASE_ID))).thenReturn(1);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_documents"),
                eq(Integer.class), eq(BASE_ID))).thenReturn(1);

        assertThatThrownBy(() -> new KnowledgeBaseService(jdbc).delete(BASE_ID))
                .isInstanceOf(ManagementConflictException.class)
                .hasMessageContaining("1 bound document")
                .hasMessageContaining("Move them to another knowledge base");
        verify(jdbc, never()).update("DELETE FROM rag_knowledge_bases WHERE knowledge_base_id = ?", BASE_ID);
    }

    @Test
    void refusesDefaultBase() {
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_knowledge_bases"),
                eq(Integer.class), eq(KnowledgeBaseService.DEFAULT_ID))).thenReturn(1);

        assertThatThrownBy(() -> new KnowledgeBaseService(jdbc)
                .delete(KnowledgeBaseService.DEFAULT_ID))
                .isInstanceOf(ManagementConflictException.class);
        verify(jdbc, never()).update("DELETE FROM rag_knowledge_bases WHERE knowledge_base_id = ?",
                KnowledgeBaseService.DEFAULT_ID);
    }
}
