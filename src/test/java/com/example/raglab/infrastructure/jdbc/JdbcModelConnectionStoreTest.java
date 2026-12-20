package com.example.raglab.infrastructure.jdbc;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;

import java.util.List;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import com.example.raglab.application.ManagementConflictException;
import com.example.raglab.application.ModelAssignment;
import com.example.raglab.application.ModelPurpose;
import org.springframework.jdbc.core.RowMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class JdbcModelConnectionStoreTest {

    @Test
    void deletesUnassignedConnection() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JdbcModelConnectionStore store = new JdbcModelConnectionStore(jdbc);
        when(jdbc.queryForList("SELECT usage_type FROM rag_model_assignments "
                + "WHERE connection_id = ? ORDER BY usage_type", String.class, "connection-1"))
                .thenReturn(List.of());

        store.deleteConnection("connection-1");

        verify(jdbc).update("DELETE FROM rag_model_connections WHERE connection_id = ?", "connection-1");
    }

    @Test
    void refusesConnectionWithPurposeAssignments() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JdbcModelConnectionStore store = new JdbcModelConnectionStore(jdbc);
        when(jdbc.queryForList("SELECT usage_type FROM rag_model_assignments "
                + "WHERE connection_id = ? ORDER BY usage_type", String.class, "connection-1"))
                .thenReturn(List.of("ANSWER", "ROUTING"));

        assertThatThrownBy(() -> store.deleteConnection("connection-1"))
                .isInstanceOf(ManagementConflictException.class)
                .hasMessageContaining("ANSWER, ROUTING")
                .hasMessageContaining("Unassign or reassign");
        verify(jdbc, never()).update("DELETE FROM rag_model_connections WHERE connection_id = ?", "connection-1");
    }

    @Test
    void persistsAndReadsEvidenceReviewUsageTypeUsingTheGenericUsageColumn() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JdbcModelConnectionStore store = new JdbcModelConnectionStore(jdbc);
        ModelAssignment assignment = new ModelAssignment(ModelPurpose.EVIDENCE_REVIEW,
                "connection-1", "review-model", Instant.EPOCH);
        ResultSet row = mock(ResultSet.class);
        when(row.getString("usage_type")).thenReturn("EVIDENCE_REVIEW");
        when(row.getString("connection_id")).thenReturn("connection-1");
        when(row.getString("model_id")).thenReturn("review-model");
        when(row.getTimestamp("updated_at")).thenReturn(Timestamp.from(Instant.EPOCH));
        when(jdbc.query(eq("SELECT * FROM rag_model_assignments ORDER BY usage_type"),
                org.mockito.ArgumentMatchers.<RowMapper<ModelAssignment>>any()))
                .thenAnswer(invocation -> List.of(invocation.<RowMapper<ModelAssignment>>getArgument(1)
                        .mapRow(row, 0)));

        store.saveAssignment(assignment);
        ModelAssignment restored = store.listAssignments().get(0);

        verify(jdbc).update(org.mockito.ArgumentMatchers.contains(
                "INSERT INTO rag_model_assignments (usage_type, connection_id, model_id, updated_at)"),
                eq("EVIDENCE_REVIEW"), eq("connection-1"), eq("review-model"), any());
        org.assertj.core.api.Assertions.assertThat(restored).isEqualTo(assignment);
    }
}
