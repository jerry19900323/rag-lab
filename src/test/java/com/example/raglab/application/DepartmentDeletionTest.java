package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class DepartmentDeletionTest {
    private static final String ID = "11111111-1111-4111-8111-111111111111";

    @Test
    void deletesOnlyWhenUsersAndGrantsAreAbsent() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(startsWith("SELECT department_id"), eq(String.class), eq(ID)))
                .thenReturn(List.of(ID));
        new DepartmentService(jdbc).delete(ID);
        verify(jdbc).update("DELETE FROM rag_departments WHERE department_id = ?", ID);
    }

    @Test
    void reportsUsersAndKnowledgeBaseGrantsBeforeDeletion() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(startsWith("SELECT department_id"), eq(String.class), eq(ID)))
                .thenReturn(List.of(ID));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM rag_users"), eq(Integer.class), eq(ID)))
                .thenReturn(2);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(DISTINCT knowledge_base_id)"),
                eq(Integer.class), eq(ID))).thenReturn(1);

        assertThatThrownBy(() -> new DepartmentService(jdbc).delete(ID))
                .isInstanceOf(ManagementConflictException.class)
                .hasMessageContaining("2 assigned users")
                .hasMessageContaining("1 knowledge base")
                .hasMessageContaining("unassign or reassign");
        verify(jdbc, never()).update("DELETE FROM rag_departments WHERE department_id = ?", ID);
    }
}
