package com.example.raglab.integration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** Provides guarded provisioning and migration preparation for dedicated MySQL integration schemas. */
final class SafeTestDatabaseBootstrap {
    private static final System.Logger LOGGER = System.getLogger(SafeTestDatabaseBootstrap.class.getName());
    static final String PRIMARY_SCHEMA = "rag_lab_integration_test";
    static final String UPGRADE_SCHEMA = "rag_lab_integration_upgrade_test";
    static final String CREATE_SCRIPT = "db/create-integration-test-databases.sql";
    private static final Pattern MYSQL_URL = Pattern.compile(
            "^jdbc:mysql://(localhost|127\\.0\\.0\\.1|\\[::1\\])(?::([0-9]{1,5}))?/([A-Za-z0-9_]+)(?:\\?([^#;]*))?$");
    private static final Pattern FORBIDDEN_OPTIONS = Pattern.compile(
            "(?i)(^|&)(database|dbname|createDatabaseIfNotExist|propertiesTransform|loadBalance|replication|host|port|socketFactory|dnsSrv|address|user|username|password)=");
    private static final Pattern INSECURE_OPTIONS = Pattern.compile(
            "(?i)(^|&)(useSSL=false|requireSSL=false|verifyServerCertificate=false|sslMode=disabled|allowPublicKeyRetrieval=true)(?:&|$)");

    private SafeTestDatabaseBootstrap() {}

    static Targets validate(Settings settings) {
        if (!settings.enabled()) throw new IllegalStateException("Integration tests are not explicitly enabled");
        if (!settings.integrationProfile()) throw new IllegalStateException("The integration-test profile is required");
        if (!settings.resetSchemas()) throw new IllegalStateException("Schema reset is required by this migration test; explicitly set rag.integration-tests.reset-test-schemas=true");
        Target primary = parse(settings.primaryUrl(), PRIMARY_SCHEMA);
        Target upgrade = parse(settings.upgradeUrl(), UPGRADE_SCHEMA);
        if (primary.port() != upgrade.port() || !primary.host().equals(upgrade.host()))
            throw new IllegalStateException("Integration schemas must use the same validated MySQL instance");
        if (blank(settings.testUsername())) throw new IllegalStateException("A dedicated integration-test database username is required");
        if (settings.createSchemas() && !settings.reuseTestCredentials()
                && (blank(settings.provisionUsername()) || blank(settings.provisionPassword())))
            throw new IllegalStateException("Schema provisioning requires explicit RAG_IT_PROVISION_USERNAME and RAG_IT_PROVISION_PASSWORD, or explicit test-credential reuse");
        return new Targets(primary, upgrade, instanceUrl(primary));
    }

    static Target parse(String jdbcUrl, String expectedSchema) {
        Matcher matcher = MYSQL_URL.matcher(jdbcUrl == null ? "" : jdbcUrl);
        if (!matcher.matches()) throw new IllegalStateException("Invalid or non-loopback integration-test MySQL JDBC URL");
        String schema = matcher.group(3);
        if (!expectedSchema.equals(schema)) throw new IllegalStateException("Integration-test URL uses an unauthorized schema name");
        String options = matcher.group(4);
        if (options != null) {
            try {
                if (FORBIDDEN_OPTIONS.matcher(URLDecoder.decode(options, StandardCharsets.UTF_8)).find())
                    throw new IllegalStateException("Integration-test JDBC URL contains a prohibited target override");
                if (INSECURE_OPTIONS.matcher(URLDecoder.decode(options, StandardCharsets.UTF_8)).find())
                    throw new IllegalStateException("Integration-test JDBC URL contains a prohibited insecure authentication or TLS option");
            } catch (IllegalArgumentException malformed) {
                throw new IllegalStateException("Integration-test JDBC URL contains malformed connection options");
            }
        }
        int port = matcher.group(2) == null ? 3306 : parsePort(matcher.group(2));
        return new Target(matcher.group(1), port, schema, options);
    }

    static String instanceUrl(Target target) {
        return "jdbc:mysql://" + target.host() + ":" + target.port() + "/"
                + (target.options() == null || target.options().isBlank() ? "" : "?" + target.options());
    }

    static void run(Settings settings, Provisioner provisioner, IdentityVerifier verifier, MigrationRunner migrations) {
        Targets targets = validate(settings);
        LOGGER.log(System.Logger.Level.INFO, "Integration tests enabled; target database configuration validated");
        if (settings.createSchemas()) {
            String username = settings.reuseTestCredentials() ? settings.testUsername() : settings.provisionUsername();
            String password = settings.reuseTestCredentials() ? settings.testPassword() : settings.provisionPassword();
            if (blank(username) || password == null) throw new IllegalStateException("Explicit database provisioning credentials are incomplete");
            LOGGER.log(System.Logger.Level.INFO, "Test schema provisioning enabled");
            provisioner.provision(targets.instanceUrl(), username, password);
            LOGGER.log(System.Logger.Level.INFO, "Test schema provisioning completed");
        } else {
            LOGGER.log(System.Logger.Level.INFO, "Test schema provisioning disabled; existing schemas will be used");
        }

        verifier.verify(settings.primaryUrl(), settings.testUsername(), settings.testPassword(), PRIMARY_SCHEMA);
        verifier.verify(settings.upgradeUrl(), settings.testUsername(), settings.testPassword(), UPGRADE_SCHEMA);
        LOGGER.log(System.Logger.Level.INFO, "Both test database identities verified");
        LOGGER.log(System.Logger.Level.INFO, "Schema reset explicitly authorized for the two fixed test schemas");

        LOGGER.log(System.Logger.Level.INFO, "Flyway migration started");
        migrations.resetAndMigrate(settings.primaryUrl(), settings.testUsername(), settings.testPassword(), null);
        migrations.resetAndMigrate(settings.upgradeUrl(), settings.testUsername(), settings.testPassword(), "14");
        LOGGER.log(System.Logger.Level.INFO, "Flyway migration completed");
    }

    static Provisioner jdbcProvisioner() {
        return (url, username, password) -> {
            ClassPathResource resource = new ClassPathResource(CREATE_SCRIPT);
            if (!resource.exists()) throw new IllegalStateException("TEST_SCHEMA_SQL_RESOURCE_MISSING: fixed provisioning SQL was not packaged for tests");
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                ScriptUtils.executeSqlScript(connection, resource);
            } catch (SQLException failure) {
                throw new IllegalStateException(sqlFailureMessage(failure, true));
            } catch (org.springframework.jdbc.datasource.init.ScriptException failure) {
                throw new IllegalStateException("TEST_SCHEMA_PROVISIONING_FAILED: fixed CREATE DATABASE statements did not complete");
            }
        };
    }

    static IdentityVerifier jdbcIdentityVerifier() {
        return (url, username, password, expected) -> {
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                verifyIdentity(connection, expected);
            } catch (SQLException failure) {
                throw new IllegalStateException(sqlFailureMessage(failure, false));
            }
        };
    }

    static MigrationRunner flywayMigrationRunner() {
        return (url, username, password, target) -> {
            var base = org.flywaydb.core.Flyway.configure().dataSource(url, username, password)
                    .locations("classpath:db/migration").cleanDisabled(false);
            base.load().clean();
            if (target != null) {
                var targetFlyway = org.flywaydb.core.Flyway.configure().dataSource(url, username, password)
                        .locations("classpath:db/migration").target(target).cleanDisabled(false).load();
                targetFlyway.migrate();
                targetFlyway.validate();
            }
            var latest = org.flywaydb.core.Flyway.configure().dataSource(url, username, password)
                    .locations("classpath:db/migration").cleanDisabled(false).load();
            latest.migrate();
            latest.validate();
        };
    }

    private static int parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535) throw new NumberFormatException();
            return port;
        } catch (NumberFormatException failure) {
            throw new IllegalStateException("Invalid MySQL port in integration-test JDBC URL");
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    static String sqlFailureMessage(SQLException failure, boolean provisioning) {
        if (failure.getErrorCode() == 1045)
            return "TEST_DATABASE_AUTHENTICATION_FAILED: verify that the configured dedicated test identity exists and is valid";
        if (failure.getErrorCode() == 1044 || "42000".equals(failure.getSQLState()))
            return provisioning
                    ? "TEST_SCHEMA_CREATE_PERMISSION_DENIED: provisioning identity needs CREATE DATABASE privilege"
                    : "TEST_DATABASE_SCHEMA_PERMISSION_DENIED: test identity needs privileges on both fixed schemas";
        if (failure.getSQLState() != null && failure.getSQLState().startsWith("08"))
            return "TEST_DATABASE_CONNECTION_FAILED: verify the validated loopback MySQL instance is available";
        return provisioning ? "TEST_SCHEMA_PROVISIONING_FAILED: fixed schema creation did not complete"
                : "TEST_DATABASE_IDENTITY_VERIFICATION_FAILED: SELECT DATABASE() did not complete";
    }

    static void verifyIdentity(Connection connection, String expectedSchema) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT DATABASE()")) {
            if (!result.next() || !expectedSchema.equals(result.getString(1)))
                throw new IllegalStateException("Connected database identity did not match the fixed integration-test target");
        }
    }

    record Target(String host, int port, String schema, String options) {}
    record Targets(Target primary, Target upgrade, String instanceUrl) {}
    record Settings(boolean enabled, boolean integrationProfile, boolean createSchemas, boolean resetSchemas,
            String primaryUrl, String upgradeUrl, String testUsername, String testPassword,
            String provisionUsername, String provisionPassword, boolean reuseTestCredentials) {}

    @FunctionalInterface interface Provisioner { void provision(String instanceUrl, String username, String password); }
    @FunctionalInterface interface IdentityVerifier { void verify(String url, String username, String password, String expectedSchema); }
    @FunctionalInterface interface MigrationRunner { void resetAndMigrate(String url, String username, String password, String targetVersion); }
}
