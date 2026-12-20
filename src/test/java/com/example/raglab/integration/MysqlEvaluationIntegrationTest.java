package com.example.raglab.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.raglab.application.EvaluationCaseDraftService;
import com.example.raglab.application.EvaluationDatasetDtos.CaseInput;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetInput;
import com.example.raglab.application.EvaluationDatasetDtos.Difficulty;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedAnswerBehavior;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceInput;
import com.example.raglab.application.EvaluationDatasetDtos.ReferenceFact;
import com.example.raglab.application.EvaluationDatasetDtos.ScopeMode;
import com.example.raglab.application.EvaluationDatasetDtos.TurnInput;
import com.example.raglab.application.EvaluationDatasetDtos.VersionPolicy;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetView;
import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.AccessDeniedException;
import com.example.raglab.application.ManagementConflictException;
import java.sql.DriverManager;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/** Runs destructive migration setup and real MySQL service tests only against dedicated loopback schemas. */
@EnabledIfSystemProperty(named = "rag.integration-tests.enabled", matches = "true")
@SpringBootTest(properties = {"rag.elasticsearch.initialize-index=false"})
@AutoConfigureMockMvc
@ActiveProfiles("integration-test")
@ContextConfiguration(initializers = MysqlEvaluationIntegrationTest.SafeDatabaseInitializer.class)
class MysqlEvaluationIntegrationTest {
    private static final String PRIMARY_SCHEMA = SafeTestDatabaseBootstrap.PRIMARY_SCHEMA;
    private static final String UPGRADE_SCHEMA = SafeTestDatabaseBootstrap.UPGRADE_SCHEMA;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EvaluationDatasetService datasets;
    @Autowired private EvaluationCaseDraftService drafts;
    @Autowired private MockMvc mvc;

    @Test
    void freshAndVersionFourteenUpgradeReachV22AndHaveExpectedConstraints() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(PRIMARY_SCHEMA);
        List<String> versions = jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success=1 "
                + "AND version IS NOT NULL ORDER BY installed_rank", String.class);
        assertThat(versions).contains("1", "14", "15", "16", "17", "18", "19", "20", "21", "22");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success=0", Integer.class))
                .isZero();
        assertIndex("rag_evaluation_turn_results", "idx_rag_eval_turn_review_queue");
        assertIndex("rag_evaluation_reviews", "idx_rag_eval_reviews_latest_queue");
        assertConstraint("rag_evaluation_case_drafts", "fk_rag_eval_draft_dataset");
        assertColumn("rag_evaluation_datasets", "revision", "bigint unsigned");
        assertColumn("rag_evaluation_generation_batches", "source_refs_json", "json");
        assertThat(readSchema(UPGRADE_SCHEMA)).isEqualTo(UPGRADE_SCHEMA);
        assertThat(maxFlywayVersion(UPGRADE_SCHEMA)).isEqualTo("22");
    }

    @Test
    void realDatasetServicePersistsMultiturnFactsAndRevisionConflicts() {
        long userId = createUser();
        var dataset = datasets.create(userId,
                new DatasetInput("it-dataset-" + UUID.randomUUID(), "integration", ScopeMode.UNRESTRICTED,
                        List.of(), null));
        CaseInput input = caseInput("CASE-" + UUID.randomUUID(), List.of(
                turn(1, "Context question", false, null, List.of()),
                new TurnInput(2, "Scored question", true, "Verified reference", ExpectedAnswerBehavior.ANSWER,
                        null, List.of(), List.of(), List.of(new ReferenceFact("duration", "17 minutes", "SUPPORTED")),
                        "", List.of())));

        var saved = datasets.saveCase(userId, dataset.id(), null, input);
        assertThat(saved.turns()).hasSize(2);
        assertThat(saved.turns().get(0).evaluationEnabled()).isFalse();
        assertThat(saved.turns().get(1).referenceFacts()).containsExactly(
                new ReferenceFact("duration", "17 minutes", "SUPPORTED"));
        assertThat(datasets.get(userId, dataset.id()).revision()).isEqualTo(2L);

        var updated = datasets.update(userId, dataset.id(),
                new DatasetInput(dataset.name() + " updated", "integration", ScopeMode.UNRESTRICTED, List.of(), 2L));
        assertThat(updated.revision()).isEqualTo(3L);
        assertThatThrownBy(() -> datasets.update(userId, dataset.id(),
                new DatasetInput(dataset.name(), "stale", ScopeMode.UNRESTRICTED, List.of(), 2L)))
                .isInstanceOf(ManagementConflictException.class);
    }

    @Test
    void realMysqlDraftSearchReturnsAccuratePagesBeyondOneHundredRows() {
        long userId = createUser();
        var dataset = createDataset(userId);
        for (int index = 0; index < 105; index++) {
            CaseInput input = caseInput("PAGE-" + index + "-" + UUID.randomUUID(),
                    List.of(turn(1, "Page search question " + index, true, null, List.of())));
            drafts.createAuthoredDraft(userId,new EvaluationCaseDraftService.AuthoredDraftRequest(
                    dataset.id(),"MANUAL",input,Map.of("sequence",index)));
        }

        var first = drafts.search(userId,new EvaluationCaseDraftService.DraftSearchFilter(dataset.id(),List.of(),
                null,null,null,null,"Page search question",null,null,null,null,"createdAt","ASC"),0,100);
        var second = drafts.search(userId,new EvaluationCaseDraftService.DraftSearchFilter(dataset.id(),List.of(),
                null,null,null,null,"Page search question",null,null,null,null,"createdAt","ASC"),1,100);

        assertThat(first.totalElements()).isEqualTo(105);
        assertThat(first.items()).hasSize(100);
        assertThat(second.totalElements()).isEqualTo(105);
        assertThat(second.items()).hasSize(5);
        assertThat(first.items()).extracting(item -> item.get("draftId"))
                .doesNotContainAnyElementsOf(second.items().stream().map(item -> item.get("draftId")).toList());
    }

    @Test
    void revisionedBatchPublishCommitsDatasetAndDraftChangesAtomically() {
        long userId = createUser();
        var firstDataset = createDataset(userId);
        var secondDataset = createDataset(userId);
        var first = approvedDraft(userId, firstDataset.id(), "CASE-A-" + UUID.randomUUID(), List.of());
        var second = approvedDraft(userId, firstDataset.id(), "CASE-B-" + UUID.randomUUID(), List.of());
        var third = approvedDraft(userId, secondDataset.id(), "CASE-C-" + UUID.randomUUID(), List.of());

        var result = drafts.batchPublishRevisioned(userId,
                List.of(new EvaluationCaseDraftService.RevisionedPublishItem(first.draftId(), first.expectedRevision()),
                        new EvaluationCaseDraftService.RevisionedPublishItem(second.draftId(), second.expectedRevision()),
                        new EvaluationCaseDraftService.RevisionedPublishItem(third.draftId(), third.expectedRevision())),
                Map.of(firstDataset.id(), 1L, secondDataset.id(), 1L), true);

        assertThat(result.results()).hasSize(3);
        assertThat(result.finalDatasetRevisions()).containsEntry(firstDataset.id(), 3L)
                .containsEntry(secondDataset.id(), 2L);
        assertThat(datasets.get(userId, firstDataset.id()).caseCount()).isEqualTo(2L);
        assertThat(datasets.get(userId, secondDataset.id()).caseCount()).isEqualTo(1L);

        var repeated = drafts.batchPublishRevisioned(userId,
                List.of(new EvaluationCaseDraftService.RevisionedPublishItem(first.draftId(), first.expectedRevision()),
                        new EvaluationCaseDraftService.RevisionedPublishItem(second.draftId(), second.expectedRevision()),
                        new EvaluationCaseDraftService.RevisionedPublishItem(third.draftId(), third.expectedRevision())),
                result.finalDatasetRevisions(), true);
        assertThat(repeated.results()).allSatisfy(item -> assertThat(item.get("idempotent")).isEqualTo(true));
        assertThat(datasets.get(userId, firstDataset.id()).caseCount()).isEqualTo(2L);
    }

    @Test
    void revisionedBatchPublishRollsBackEarlierPublicationWhenLaterSourceFails() {
        long userId = createUser();
        var dataset = createDataset(userId);
        var first = drafts.createAuthoredDraft(userId,
                new EvaluationCaseDraftService.AuthoredDraftRequest(dataset.id(), "MANUAL",
                        caseInput("ROLLBACK-A-" + UUID.randomUUID(), List.of(turn(1, "first", true, null, List.of()))), Map.of()));
        var second = drafts.createAuthoredDraft(userId,
                new EvaluationCaseDraftService.AuthoredDraftRequest(dataset.id(), "MANUAL",
                        caseInput("ROLLBACK-B-" + UUID.randomUUID(), List.of(turn(1, "second", true, null, List.of()))), Map.of()));
        String failingId = String.valueOf(first.get("draftId")).compareTo(String.valueOf(second.get("draftId"))) > 0
                ? String.valueOf(first.get("draftId")) : String.valueOf(second.get("draftId"));
        Map<String, Object> failing = failingId.equals(first.get("draftId")) ? first : second;
        CaseInput withMissingSource = caseInput("ROLLBACK-MISSING-" + UUID.randomUUID(), List.of(turn(1, "missing source", true, null,
                        List.of(new ExpectedSourceInput("missing-document-" + UUID.randomUUID(), "private.txt",
                                VersionPolicy.FIXED, UUID.randomUUID().toString(), 0)))));
        long failingRevision = ((Number) failing.get("revision")).longValue();
        drafts.update(userId, failingId, failingRevision, withMissingSource, null);
        var ordered = List.of(first, second).stream().map(row -> String.valueOf(row.get("draftId")))
                .sorted().toList();
        List<EvaluationCaseDraftService.RevisionedPublishItem> approved = new ArrayList<>();
        for (String draftId : ordered) {
            Map<String, Object> detail = drafts.get(userId, draftId);
            long revision = ((Number) detail.get("revision")).longValue();
            drafts.submit(userId, draftId, revision);
            Map<String, Object> pending = drafts.get(userId, draftId);
            long pendingRevision = ((Number) pending.get("revision")).longValue();
            Map<String, Object> reviewed = drafts.review(userId, draftId, pendingRevision,
                    new EvaluationCaseDraftService.ReviewInput(EvaluationCaseDraftService.ReviewDecision.APPROVE,
                            "integration approval"));
            approved.add(new EvaluationCaseDraftService.RevisionedPublishItem(draftId,
                    ((Number) reviewed.get("revision")).longValue()));
        }
        long before = datasets.get(userId, dataset.id()).revision();

        assertThatThrownBy(() -> drafts.batchPublishRevisioned(userId, approved,
                Map.of(dataset.id(), before), true)).isInstanceOf(RuntimeException.class);

        assertThat(datasets.get(userId, dataset.id()).revision()).isEqualTo(before);
        assertThat(datasets.get(userId, dataset.id()).caseCount()).isZero();
        assertThat(approved.stream().map(EvaluationCaseDraftService.RevisionedPublishItem::draftId)
                .map(id -> drafts.get(userId, id).get("reviewStatus")).toList())
                .containsOnly("APPROVED");
    }

    @Test
    void concurrentDatasetEditsAllowOnlyOneWriterAtTheSameRevision() throws Exception {
        long userId = createUser();
        DatasetView dataset = createDataset(userId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = executor.submit(() -> concurrentUpdate(userId, dataset, ready, start, "first"));
            Future<Boolean> second = executor.submit(() -> concurrentUpdate(userId, dataset, ready, start, "second"));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(datasets.get(userId, dataset.id()).revision()).isEqualTo(2L);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentRequestsPublishingTheSameDraftCreateOnlyOneCase() throws Exception {
        long userId = createUser();
        DatasetView dataset = createDataset(userId);
        var approved = approvedDraft(userId, dataset.id(), "CONCURRENT-" + UUID.randomUUID(), List.of());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<EvaluationCaseDraftService.BatchPublishResult> first = executor.submit(() -> concurrentPublish(
                    userId, dataset.id(), approved, ready, start));
            Future<EvaluationCaseDraftService.BatchPublishResult> second = executor.submit(() -> concurrentPublish(
                    userId, dataset.id(), approved, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var firstResult = first.get(20, TimeUnit.SECONDS);
            var secondResult = second.get(20, TimeUnit.SECONDS);
            assertThat(List.of(firstResult, secondResult).stream()
                    .flatMap(result -> result.results().stream()).filter(item -> Boolean.TRUE.equals(item.get("idempotent"))))
                    .hasSize(1);
            assertThat(datasets.get(userId, dataset.id()).caseCount()).isEqualTo(1L);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void datasetReadDoesNotCrossInstitutionBoundary() {
        long ownerId = createUser();
        long otherId = createUser();
        DatasetView dataset = createDataset(ownerId);
        assertThatThrownBy(() -> datasets.get(otherId, dataset.id())).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void realBearerFilterRejectsUnauthenticatedEvaluationRequest() throws Exception {
        mvc.perform(get("/api/evaluation-datasets")).andExpect(status().isUnauthorized());
    }

    private boolean concurrentUpdate(long userId, DatasetView dataset, CountDownLatch ready,
            CountDownLatch start, String suffix) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent test start timed out");
        try {
            datasets.update(userId, dataset.id(), new DatasetInput(dataset.name() + "-" + suffix,
                    suffix, ScopeMode.UNRESTRICTED, List.of(), dataset.revision()));
            return true;
        } catch (ManagementConflictException expected) {
            return false;
        }
    }

    private EvaluationCaseDraftService.BatchPublishResult concurrentPublish(long userId, String datasetId,
            EvaluationCaseDraftService.DraftRevision draft, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent publish start timed out");
        return drafts.batchPublishRevisioned(userId,
                List.of(new EvaluationCaseDraftService.RevisionedPublishItem(draft.draftId(), draft.expectedRevision())),
                Map.of(datasetId, 1L), true);
    }

    private DatasetView createDataset(long userId) {
        return datasets.create(userId, new DatasetInput("it-dataset-" + UUID.randomUUID(), "integration",
                ScopeMode.UNRESTRICTED, List.of(), null));
    }

    private long createUser() {
        String departmentId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO rag_departments(department_id,name,status,created_at,updated_at) VALUES(?,?,'ACTIVE',?,?)",
                departmentId, "it-department-" + UUID.randomUUID(), java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
        String username = "it-user-" + UUID.randomUUID();
        jdbc.update("INSERT INTO rag_users(username,password_hash,display_name,status,created_at,updated_at,department_id,account_source) "
                        + "VALUES(?,?,?,'ACTIVE',?,? ,?,'INTERNAL')",
                username, "not-a-login-hash", "Integration User", java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now), departmentId);
        return jdbc.queryForObject("SELECT user_id FROM rag_users WHERE username=?", Long.class, username);
    }

    private EvaluationCaseDraftService.DraftRevision approvedDraft(long userId, String datasetId,
            String caseCode, List<ExpectedSourceInput> sources) {
        Map<String, Object> created = drafts.createAuthoredDraft(userId,
                new EvaluationCaseDraftService.AuthoredDraftRequest(datasetId, "MANUAL",
                        caseInput(caseCode, List.of(turn(1, "Question " + caseCode, true, null, sources))), Map.of()));
        String id = String.valueOf(created.get("draftId"));
        Map<String, Object> submitted = drafts.submit(userId, id, ((Number) created.get("revision")).longValue());
        Map<String, Object> approved = drafts.review(userId, id, ((Number) submitted.get("revision")).longValue(),
                new EvaluationCaseDraftService.ReviewInput(EvaluationCaseDraftService.ReviewDecision.APPROVE, "approved"));
        return new EvaluationCaseDraftService.DraftRevision(id, ((Number) approved.get("revision")).longValue());
    }

    private TurnInput turn(int index, String question, boolean scored, String reference, List<ExpectedSourceInput> sources) {
        return new TurnInput(index, question, scored, reference,
                reference == null ? null : ExpectedAnswerBehavior.ANSWER, null, List.of(), List.of(), List.of(), "", sources);
    }

    private CaseInput caseInput(String code, List<TurnInput> turns) {
        return new CaseInput(code, code, "integration", Difficulty.MEDIUM, List.of("integration"), true, 0, turns, 1L);
    }

    private void assertIndex(String table, String index) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=?", Integer.class, table, index);
        assertThat(count).isEqualTo(1);
    }

    private void assertConstraint(String table, String constraint) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints "
                + "WHERE table_schema=DATABASE() AND table_name=? AND constraint_name=?", Integer.class, table, constraint);
        assertThat(count).isEqualTo(1);
    }

    private void assertColumn(String table, String column, String type) {
        String actual = jdbc.queryForObject("SELECT column_type FROM information_schema.columns "
                + "WHERE table_schema=DATABASE() AND table_name=? AND column_name=?", String.class, table, column);
        assertThat(actual).isEqualTo(type);
    }

    private String readSchema(String schema) {
        String url = System.getenv("RAG_IT_UPGRADE_DB_URL");
        if (url == null || url.isBlank()) url = "jdbc:mysql://127.0.0.1:3306/" + schema;
        try (Connection connection = DriverManager.getConnection(url,
                System.getenv().getOrDefault("RAG_IT_DB_USERNAME", "rag_it"),
                System.getenv().getOrDefault("RAG_IT_DB_PASSWORD", ""));
             var statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT DATABASE()")) {
            if (!result.next()) throw new IllegalStateException("Could not verify integration schema");
            return result.getString(1);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not verify isolated integration schema " + schema, failure);
        }
    }

    private String maxFlywayVersion(String schema) {
        String url = System.getenv("RAG_IT_UPGRADE_DB_URL");
        if (url == null || url.isBlank()) url = "jdbc:mysql://127.0.0.1:3306/" + schema;
        try (Connection connection = DriverManager.getConnection(url,
                System.getenv().getOrDefault("RAG_IT_DB_USERNAME", "rag_it"),
                System.getenv().getOrDefault("RAG_IT_DB_PASSWORD", ""));
             var statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT version FROM flyway_schema_history "
                     + "WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1")) {
            if (!result.next()) throw new IllegalStateException("Upgrade schema has no Flyway history");
            return result.getString(1);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not read upgrade schema migration state", failure);
        }
    }

    /** Initializes only explicitly named loopback test schemas; it never cleans any other schema. */
    public static class SafeDatabaseInitializer implements org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext> {
        @Override
        public void initialize(org.springframework.context.ConfigurableApplicationContext context) {
            var environment = context.getEnvironment();
            boolean profile = java.util.Arrays.asList(environment.getActiveProfiles()).contains("integration-test");
            boolean reuseTestCredentials = Boolean.parseBoolean(environment.getProperty(
                    "rag.integration-tests.provision.use-test-credentials", "false"));
            SafeTestDatabaseBootstrap.Settings settings = new SafeTestDatabaseBootstrap.Settings(
                    Boolean.parseBoolean(environment.getProperty("rag.integration-tests.enabled", "false")),
                    profile,
                    Boolean.parseBoolean(environment.getProperty("rag.integration-tests.create-test-schemas", "false")),
                    Boolean.parseBoolean(environment.getProperty("rag.integration-tests.reset-test-schemas", "false")),
                    environment.getProperty("spring.datasource.url"),
                    environment.getProperty("rag.integration-tests.upgrade-url"),
                    environment.getProperty("spring.datasource.username"),
                    environment.getProperty("spring.datasource.password", ""),
                    environment.getProperty("rag.integration-tests.provision.username"),
                    environment.getProperty("rag.integration-tests.provision.password"),
                    reuseTestCredentials);
            SafeTestDatabaseBootstrap.run(settings, SafeTestDatabaseBootstrap.jdbcProvisioner(),
                    SafeTestDatabaseBootstrap.jdbcIdentityVerifier(), SafeTestDatabaseBootstrap.flywayMigrationRunner());
            System.getLogger(getClass().getName()).log(System.Logger.Level.INFO,
                    "Integration test schemas verified and Flyway migrations completed");
            }
    }
}
