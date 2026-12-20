package com.example.raglab.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import org.springframework.core.io.ClassPathResource;

class SafeTestDatabaseBootstrapTest {
    private static final String PRIMARY = "jdbc:mysql://127.0.0.1:3306/rag_lab_integration_test?useUnicode=true&serverTimezone=UTC";
    private static final String UPGRADE = "jdbc:mysql://127.0.0.1:3306/rag_lab_integration_upgrade_test?useUnicode=true&serverTimezone=UTC";

    @Test
    void integrationMustBeExplicitAndUseTheIntegrationProfile() {
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.validate(new SafeTestDatabaseBootstrap.Settings(false,
                true, false, true, PRIMARY, UPGRADE, "test-user", "test-secret", null, null, false)))
                .hasMessageContaining("not explicitly enabled");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.validate(new SafeTestDatabaseBootstrap.Settings(true,
                false, false, true, PRIMARY, UPGRADE, "it", "", null, null, false)))
                .hasMessageContaining("integration-test profile");
    }

    @Test
    void provisioningAndDestructiveResetSwitchesAreIndependent() {
        var existingOnly = settings(false, false, true, PRIMARY, UPGRADE);
        var calls = new ArrayList<String>();
        SafeTestDatabaseBootstrap.run(existingOnly, (url, user, pass) -> calls.add("create"),
                (url, user, pass, schema) -> calls.add("verify:" + schema),
                (url, user, pass, target) -> calls.add("migrate:" + target));
        assertThat(calls).containsExactly("verify:rag_lab_integration_test", "verify:rag_lab_integration_upgrade_test",
                "migrate:null", "migrate:14");

        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.run(settings(true, false, false, PRIMARY, UPGRADE),
                (url, user, pass) -> calls.add("create"), (url, user, pass, schema) -> calls.add("verify"),
                (url, user, pass, target) -> calls.add("migrate")))
                .hasMessageContaining("reset-test-schemas=true");
    }

    @Test
    void validatesBothTargetsBeforeProvisioningOrAnyMigration() {
        var calls = new ArrayList<String>();
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.run(settings(true, true, true, PRIMARY,
                "jdbc:mysql://127.0.0.1:3307/rag_lab_integration_upgrade_test"),
                (url, user, pass) -> calls.add("provision"), (url, user, pass, schema) -> calls.add("verify"),
                (url, user, pass, target) -> calls.add("migrate")))
                .hasMessageContaining("same validated MySQL instance");
        assertThat(calls).isEmpty();
    }

    @Test
    void validatesEveryDatabaseIdentityBeforeCleaningEitherSchema() {
        var calls = new ArrayList<String>();
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.run(settings(false, true, true, PRIMARY, UPGRADE),
                (url, user, pass) -> calls.add("provision"), (url, user, pass, schema) -> {
                    calls.add("verify:" + schema);
                    if (schema.equals(SafeTestDatabaseBootstrap.UPGRADE_SCHEMA))
                        throw new IllegalStateException("identity mismatch");
                }, (url, user, pass, target) -> calls.add("clean/migrate:" + target)))
                .hasMessageContaining("identity mismatch");
        assertThat(calls).containsExactly("verify:rag_lab_integration_test", "verify:rag_lab_integration_upgrade_test");
    }

    @Test
    void provisioningUsesOnlyExplicitProvisioningIdentityOrExplicitReuse() {
        var calls = new ArrayList<String>();
        SafeTestDatabaseBootstrap.run(settings(true, true, true, PRIMARY, UPGRADE),
                (url, user, pass) -> calls.add("provision:" + url + ":" + user + ":" + pass),
                (url, user, pass, schema) -> calls.add("verify:" + user),
                (url, user, pass, target) -> calls.add("migrate:" + user));
        assertThat(calls.get(0)).contains("jdbc:mysql://127.0.0.1:3306/?useUnicode=true&serverTimezone=UTC")
                .contains(":provisioner:provision-secret");
        assertThat(calls).filteredOn(value -> value.startsWith("verify:") || value.startsWith("migrate:"))
                .allSatisfy(value -> assertThat(value).contains("test-user"));
    }

    @Test
    void rejectsBusinessSchemasRemoteHostsInvalidPortsAndTargetOverrides() {
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql://127.0.0.1:3306/rag_lab",
                SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("unauthorized schema");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql://example.com:3306/rag_lab_integration_test", SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("non-loopback");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql://localhost:70000/rag_lab_integration_test", SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("Invalid MySQL port");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql://localhost/rag_lab_integration_test?createDatabaseIfNotExist=true", SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("prohibited target override");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql://localhost/rag_lab_integration_test?useSSL=false", SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("insecure authentication or TLS");
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.parse("jdbc:mysql:loadbalance://localhost/rag_lab_integration_test", SafeTestDatabaseBootstrap.PRIMARY_SCHEMA))
                .hasMessageContaining("Invalid or non-loopback");
    }

    @Test
    void requiresExplicitProvisioningCredentialsAndKeepsDatabaseRolesSeparate() {
        var missing = new SafeTestDatabaseBootstrap.Settings(true, true, true, true, PRIMARY, UPGRADE,
                "test-user", "test-secret", "", "", false);
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.validate(missing)).hasMessageContaining("explicit RAG_IT_PROVISION");
        var reused = new SafeTestDatabaseBootstrap.Settings(true, true, true, true, PRIMARY, UPGRADE,
                "test-user", "test-secret", null, null, true);
        assertThat(SafeTestDatabaseBootstrap.validate(reused).primary().schema()).isEqualTo(SafeTestDatabaseBootstrap.PRIMARY_SCHEMA);
    }

    @Test
    void loadsOnlyFixedIdempotentCreateStatementsFromClasspathResource() throws Exception {
        var resource = new ClassPathResource(SafeTestDatabaseBootstrap.CREATE_SCRIPT);
        String sql;
        try (var input = resource.getInputStream()) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(sql).containsOnlyOnce("CREATE DATABASE IF NOT EXISTS rag_lab_integration_test")
                .containsOnlyOnce("CREATE DATABASE IF NOT EXISTS rag_lab_integration_upgrade_test")
                .doesNotContain("DROP ", "TRUNCATE", "DELETE ", "UPDATE ", "GRANT ", "ALTER USER");
    }

    @Test
    void categorizesProvisioningAndTestIdentityFailuresWithoutExposingConnectionDetails() {
        assertThat(SafeTestDatabaseBootstrap.sqlFailureMessage(new SQLException("secret host", "42000", 1044), true))
                .contains("TEST_SCHEMA_CREATE_PERMISSION_DENIED").doesNotContain("secret host");
        assertThat(SafeTestDatabaseBootstrap.sqlFailureMessage(new SQLException("auth detail", "28000", 1045), false))
                .contains("TEST_DATABASE_AUTHENTICATION_FAILED").doesNotContain("auth detail");
        assertThat(SafeTestDatabaseBootstrap.sqlFailureMessage(new SQLException("network detail", "08001"), false))
                .contains("TEST_DATABASE_CONNECTION_FAILED").doesNotContain("network detail");
    }

    @Test
    void checksActualSelectedDatabaseAndClosesIdentityQueryResources() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet result = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT DATABASE()")).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getString(1)).thenReturn("rag_lab_integration_upgrade_test");

        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.verifyIdentity(connection,
                SafeTestDatabaseBootstrap.PRIMARY_SCHEMA)).hasMessageContaining("identity did not match");
        verify(result).close();
        verify(statement).close();
    }

    @Test
    void schemaIdentityMismatchStopsTheInitializer() {
        var calls = new ArrayList<String>();
        assertThatThrownBy(() -> SafeTestDatabaseBootstrap.run(settings(false, true, true, PRIMARY, UPGRADE),
                (url, user, pass) -> calls.add("provision"), (url, user, pass, schema) -> {
                    if (!schema.equals(SafeTestDatabaseBootstrap.PRIMARY_SCHEMA)) throw new IllegalStateException("wrong identity");
                    calls.add("verified-primary");
                }, (url, user, pass, target) -> calls.add("migration")))
                .hasMessageContaining("wrong identity");
        assertThat(calls).containsExactly("verified-primary");
    }

    private SafeTestDatabaseBootstrap.Settings settings(boolean create, boolean provision, boolean reset,
            String primary, String upgrade) {
        return new SafeTestDatabaseBootstrap.Settings(true, true, create, reset, primary, upgrade, "test-user",
                "test-secret", provision ? "provisioner" : null, provision ? "provision-secret" : null, false);
    }
}
