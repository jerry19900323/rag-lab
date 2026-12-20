# Isolated MySQL integration tests

`MysqlEvaluationIntegrationTest` is opt-in and is the only test entry point that creates or resets test schemas.
Ordinary `mvn test` does not run Flyway against MySQL. The full-context route test replaces `JdbcTemplate`, disables
the Elasticsearch index initializer, suppresses administrator bootstrap, and mocks the scheduled cleanup job.

## Safety model

The suite recognizes only these schemas, in these roles:

* `rag_lab_integration_test` — reset and migrated through the latest project migration.
* `rag_lab_integration_upgrade_test` — reset, migrated through V14, then upgraded to the latest migration.

Both URLs must be loopback MySQL URLs on the same host and effective port. The initializer validates both URLs before
any database write, optionally provisions both schemas with the fixed classpath SQL, connects to both with the
dedicated test identity and checks `SELECT DATABASE()` for both before allowing either schema to be cleaned. It then
cleans only these two verified schemas. The initializer never runs `DROP DATABASE`, and refuses every other schema.
No URL, username, or password is written to logs.

The provisioning switch and reset switch are independent:

* `rag.integration-tests.enabled=true` explicitly enables this integration suite.
* `rag.integration-tests.create-test-schemas=true` permits only the two fixed `CREATE DATABASE IF NOT EXISTS`
  statements. It defaults to `false`.
* `rag.integration-tests.reset-test-schemas=true` authorizes the destructive Flyway `clean()` of the two verified
  schemas. It is required by this migration test and is never implied by either of the other switches.

If schema creation is disabled, the two schemas must already exist. The initializer still verifies both identities
before cleanup. `scripts/create-integration-test-databases.sql` is mapped into the test classpath by Maven; the test
does not depend on the current working directory or execute arbitrary external SQL.

## Database accounts and environment

Prepare two identities without putting credentials in source control:

* Provisioning identity: only needed when `RAG_IT_CREATE_TEST_SCHEMAS=true`. It needs `CREATE DATABASE` on the
  MySQL instance. The application does not create users or grant privileges.
* Test identity: needs the DDL and DML privileges required by Flyway and the integration tests, scoped to only the
  two schemas above. It is used for `SELECT DATABASE()`, Flyway, and test operations, never for provisioning unless
  explicit test-credential reuse is enabled.

The profile defaults to loopback port 3306 and the fixed schema names. Set credentials through the IDE environment
or a local secret manager:

```text
RAG_IT_DB_URL=jdbc:mysql://127.0.0.1:3306/rag_lab_integration_test?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC
RAG_IT_UPGRADE_DB_URL=jdbc:mysql://127.0.0.1:3306/rag_lab_integration_upgrade_test?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC
RAG_IT_DB_USERNAME=rag_it
RAG_IT_DB_PASSWORD=<local-secret>
RAG_IT_CREATE_TEST_SCHEMAS=true
RAG_IT_PROVISION_USERNAME=<provisioning-account>
RAG_IT_PROVISION_PASSWORD=<local-secret>
```

If the dedicated test account itself has the necessary `CREATE DATABASE` privilege, it can be explicitly reused by
setting `RAG_IT_PROVISION_USE_TEST_CREDENTIALS=true`; do not provide production `DB_USERNAME`/`DB_PASSWORD` as a
fallback. Setting the provisioning identity without enabling creation does not cause a database write.

## Run from IntelliJ IDEA

1. Create a **JUnit** Run Configuration.
2. Set **Test kind** to `Class` and **Class** to
   `com.example.raglab.integration.MysqlEvaluationIntegrationTest`.
3. Keep the class's `@ActiveProfiles("integration-test")`; no separate application launch is needed.
4. Add these **VM options**:

   ```text
   -Drag.integration-tests.enabled=true -Drag.integration-tests.create-test-schemas=true -Drag.integration-tests.reset-test-schemas=true
   ```

5. Add the environment variables above with values from the local secret store. For an existing-schema run, set
   `RAG_IT_CREATE_TEST_SCHEMAS=false` and omit provisioning credentials. For explicit same-identity provisioning,
   set `RAG_IT_PROVISION_USE_TEST_CREDENTIALS=true` and omit the `RAG_IT_PROVISION_*` username/password pair.
6. Run the class. On later runs the `CREATE DATABASE IF NOT EXISTS` step is idempotent, while reset remains separately
   authorized and clears only the two dedicated schemas before migration.

Equivalent Maven command:

```bash
mvn -Drag.integration-tests.enabled=true \
    -Drag.integration-tests.create-test-schemas=true \
    -Drag.integration-tests.reset-test-schemas=true \
    -Dtest=MysqlEvaluationIntegrationTest test
```

The environment variables are the same as the IDEA configuration. Do not put passwords on the command line.

## Expected logs and common failures

The initializer logs only completed stages: integration enablement/configuration validation, provisioning enabled or
disabled, provisioning completion, both database identities verified, reset authorization, and Flyway start/completion.
It does not log credentials or complete JDBC URLs.

* **Integration tests are not explicitly enabled** — add the enable VM option above.
* **The integration-test profile is required** — run the test class as documented; do not remove its active profile.
* **Reset authorization is required** — explicitly set the reset VM option. This test intentionally cleans its two
  dedicated schemas on each run.
* **Provisioning credentials required** — set the separate `RAG_IT_PROVISION_*` values, or explicitly enable reuse
  only if the scoped test account has CREATE DATABASE privilege.
* **Invalid/non-loopback URL or unauthorized schema** — use only the two exact loopback URLs above. Remote, multi-host,
  load-balanced, database-override, and target-changing connection options are rejected.
* **Provisioning failed** — verify the provisioning account exists and has CREATE DATABASE privilege. The app does not
  create or alter accounts.
* **Identity verification failed** — verify each test URL, account grants, and actual selected schema. Neither schema
  is cleaned unless both `SELECT DATABASE()` checks succeed.
* **Migration failed** — inspect Flyway's migration error and the dedicated test schemas; do not run `repair` or disable
  validation to bypass a migration defect.

## Migration sequence and test scope

Flyway's configured validation runs as part of `migrate()`. A standalone `validate()` against an empty schema would
reject resolved migrations that are still pending, so the initializer does not do that. The primary schema is cleaned,
migrated to latest, and validated afterward. The upgrade schema is cleaned, migrated to target V14, validated at that
target, migrated to latest, then validated again.

The suite contains nine real-MySQL integration tests. It uses real Spring services, JDBC, Flyway, and transaction
management; it must only be reported as passed after the opt-in IDEA/Maven run succeeds. Ordinary unit/Mock tests and
ApplicationContext route tests do not prove MySQL migration, transaction rollback, or database concurrency behavior.
This implementation was not run against MySQL by Codex.
