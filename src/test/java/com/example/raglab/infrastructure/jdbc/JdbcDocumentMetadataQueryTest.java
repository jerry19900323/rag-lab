package com.example.raglab.infrastructure.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.raglab.application.DocumentSummary;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class JdbcDocumentMetadataQueryTest {
    @Test
    void filenameHintQueriesOnlyAuthorizedDocumentIds() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcDocumentMetadataQuery query = new JdbcDocumentMetadataQuery(jdbc);

        assertEquals(List.of(), query.findByExactFileName("manual.pdf", 2, List.of()));
        verifyNoInteractions(jdbc);

        query.findByExactFileName("manual.pdf", 2, List.of("allowed-1", "allowed-2"));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<DocumentSummary>>any(),
                arguments.capture());
        assertTrue(sql.getValue().contains("file_name = ? AND document_id IN (?,?)"));
        assertEquals(List.of("manual.pdf", "allowed-1", "allowed-2", 2),
                java.util.Arrays.asList(arguments.getValue()));
    }

    @Test
    void filenameHintCanBeRestrictedToReadableDatasetKnowledgeBases() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        JdbcDocumentMetadataQuery query = new JdbcDocumentMetadataQuery(jdbc);

        query.findByExactFileName("manual.pdf", 2, List.of("allowed-1", "allowed-2"), List.of("kb-a"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<DocumentSummary>>any(),
                arguments.capture());
        assertTrue(sql.getValue().contains("document_id IN (?,?) AND knowledge_base_id IN (?)"));
        assertEquals(List.of("manual.pdf", "allowed-1", "allowed-2", "kb-a", 2),
                java.util.Arrays.asList(arguments.getValue()));
    }
}
