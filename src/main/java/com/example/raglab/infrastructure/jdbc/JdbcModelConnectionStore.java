package com.example.raglab.infrastructure.jdbc;

import com.example.raglab.application.ModelAssignment;
import com.example.raglab.application.ModelConnection;
import com.example.raglab.application.ModelConnectionStore;
import com.example.raglab.application.ManagementConflictException;
import com.example.raglab.application.ModelProvider;
import com.example.raglab.application.ModelPurpose;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** JDBC persistence for administrator-managed model settings. */
@Component
public class JdbcModelConnectionStore implements ModelConnectionStore {

    private final JdbcTemplate jdbc;

    public JdbcModelConnectionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<ModelConnection> listConnections() {
        return jdbc.query("SELECT * FROM rag_model_connections ORDER BY created_at, connection_id", this::connection);
    }

    @Override
    public Optional<ModelConnection> findConnection(String id) {
        return jdbc.query("SELECT * FROM rag_model_connections WHERE connection_id = ?", this::connection, id)
                .stream().findFirst();
    }

    @Override
    public void saveConnection(ModelConnection connection) {
        jdbc.update("""
                INSERT INTO rag_model_connections
                    (connection_id, name, provider, account_id, api_base_url,
                     api_key_encrypted, enabled, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE name = VALUES(name), provider = VALUES(provider),
                    account_id = VALUES(account_id), api_base_url = VALUES(api_base_url),
                    api_key_encrypted = VALUES(api_key_encrypted), enabled = VALUES(enabled),
                    updated_at = VALUES(updated_at)
                """, connection.connectionId(), connection.name(), connection.provider().name(),
                connection.accountId(), connection.apiBaseUrl(), connection.encryptedApiKey(), connection.enabled(),
                Timestamp.from(connection.createdAt()), Timestamp.from(connection.updatedAt()));
    }

    @Override
    @Transactional
    public void deleteConnection(String id) {
        jdbc.queryForList("SELECT connection_id FROM rag_model_connections WHERE connection_id = ? FOR UPDATE",
                String.class, id);
        var purposes = jdbc.queryForList("SELECT usage_type FROM rag_model_assignments "
                + "WHERE connection_id = ? ORDER BY usage_type", String.class, id);
        if (!purposes.isEmpty()) {
            throw new ManagementConflictException(
                    "This model connection is still assigned to " + String.join(", ", purposes)
                    + ". Unassign or reassign these purposes before deleting the connection.");
        }
        jdbc.update("DELETE FROM rag_model_connections WHERE connection_id = ?", id);
    }

    @Override
    public List<ModelAssignment> listAssignments() {
        return jdbc.query("SELECT * FROM rag_model_assignments ORDER BY usage_type", this::assignment);
    }

    @Override
    public Optional<ModelAssignment> findAssignment(ModelPurpose purpose) {
        return jdbc.query("SELECT * FROM rag_model_assignments WHERE usage_type = ?",
                this::assignment, purpose.name()).stream().findFirst();
    }

    @Override
    public void saveAssignment(ModelAssignment assignment) {
        jdbc.update("""
                INSERT INTO rag_model_assignments (usage_type, connection_id, model_id, updated_at)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE connection_id = VALUES(connection_id),
                    model_id = VALUES(model_id), updated_at = VALUES(updated_at)
                """, assignment.purpose().name(), assignment.connectionId(), assignment.modelId(),
                Timestamp.from(assignment.updatedAt()));
    }

    private ModelConnection connection(ResultSet row, int ignored) throws SQLException {
        return new ModelConnection(row.getString("connection_id"), row.getString("name"),
                ModelProvider.valueOf(row.getString("provider")), row.getString("api_key_encrypted"),
                row.getBoolean("enabled"), row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("updated_at").toInstant(), row.getString("account_id"),
                row.getString("api_base_url"));
    }

    private ModelAssignment assignment(ResultSet row, int ignored) throws SQLException {
        return new ModelAssignment(ModelPurpose.valueOf(row.getString("usage_type")),
                row.getString("connection_id"), row.getString("model_id"),
                row.getTimestamp("updated_at").toInstant());
    }
}
