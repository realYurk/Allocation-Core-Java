package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real PostgreSQL tests, with a fresh schema per case inside the configured test database. */
@EnabledIfSystemProperty(named = "postgres.url", matches = ".+")
class JdbcPostgresTest {

    @TempDir
    Path directory;

    private PGSimpleDataSource admin;
    private PGSimpleDataSource dataSource;
    private String schema;
    private JdbcRunRepository repository;

    @BeforeEach
    void createSchema() throws IOException, SQLException {
        admin = dataSource();
        String name = "alloc_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + name);
        }
        schema = name;
        dataSource = dataSource();
        dataSource.setCurrentSchema(schema);
        applySql(Path.of("..", "ddl", "allocation-postgres.sql"));
        repository = new JdbcRunRepository(dataSource);
    }

    @AfterEach
    void dropTestSchema() throws SQLException {
        if (schema != null) {
            try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void reconcilesAndPagesEverySparseResultExactlyOnce() throws IOException, SQLException {
        JdbcServiceTest.assertSparseResultPages(directory, repository, dataSource);
    }

    @Test
    void recoversOnlyUnpublishedEvidence() {
        RunRecoveryTest.assertRecoveryRemovesStagedEvidence(repository);
    }

    @Test
    void readsFrozenSourceAndLineageEvidence() throws IOException {
        JdbcProvenanceTest.assertGoldenTrace(dataSource, directory);
    }

    @Test
    void pagesLedgerDecisionsByExactTargetRow() {
        JdbcProvenanceTest.assertTargetRowLedgerPaging(dataSource);
    }

    @Test
    void storesLongProvenanceSubjectsAndRecoversUnpublishedRows() throws SQLException {
        JdbcProvenanceTest.assertCleanup(dataSource);
    }

    @Test
    void keepsDistinctTenantAndIdempotencyKeysDistinct() {
        JdbcRunRepository first = new JdbcRunRepository(dataSource, () -> "Tenant-é");
        JdbcRunRepository second = new JdbcRunRepository(dataSource, () -> "tenant-é");
        first.insert(running("run-1", "Batch-é"));
        assertTrue(second.find("run-1").isEmpty());
        assertTrue(second.findByIdempotencyKey("Batch-é").isEmpty());
        second.insert(running("run-2", "Batch-é"));
        first.insert(running("run-3", "batch-e "));
        assertEquals("run-1", first.findByIdempotencyKey("Batch-é").orElseThrow().runId());
        assertEquals("run-2", second.findByIdempotencyKey("Batch-é").orElseThrow().runId());
        assertEquals("run-3", first.findByIdempotencyKey("batch-e ").orElseThrow().runId());
        assertTrue(first.findByIdempotencyKey("batch-e").isEmpty());
    }

    @Test
    void twoServiceInstancesConvergeOnOnePublishedRun() throws Exception {
        writeInputs("P1", "0.01");
        RunCommand command = command("period-close");
        String runId;
        try (var first = service(); var second = service(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var one = callers.submit(() -> {
                start.await();
                return first.submit(command);
            });
            var two = callers.submit(() -> {
                start.await();
                return second.submit(command);
            });
            start.countDown();
            var submitted = one.get(15, TimeUnit.SECONDS);
            var retried = two.get(15, TimeUnit.SECONDS);
            runId = submitted.runId();
            assertEquals(runId, retried.runId());
            assertTrue(submitted.idempotentReplay() ^ retried.idempotentReplay());
            assertEquals("0.01", first.await(runId, Duration.ofSeconds(15)).conservation().output().format());
        }

        try (var reopened = service()) {
            var replay = reopened.submit(command);
            assertTrue(replay.idempotentReplay());
            assertEquals(runId, replay.runId());
            assertEquals(1, reopened.result(runId, 1, 10).total());
            var step = reopened.explain(runId, Map.of("plant", "P1", "account", "A1")).steps().getFirst();
            assertTrue(step.gotResidual());
            assertEquals(0, step.remainderRank());

            writeInputs("P1", "0.02");
            var error = assertThrows(AllocationException.class, () -> reopened.submit(command));
            assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, error.code());
        }
    }

    @Test
    void aFailedPublicationDiscardsEvenPreviouslyFlushedBatches() {
        var record = running("unpublished", null);
        repository.insert(record);
        var coordinate = new Coord(new String[]{"P1", "A1"});
        var failure = assertThrows(IllegalStateException.class,
                () -> repository.writeAndPublish(record.runId(), writer -> {
                    for (int i = 0; i < 1_001; i++) {
                        writer.result(new RunSink.ResultLine("st1", "row-" + i, coordinate, 1));
                    }
                    throw new IllegalStateException("simulated failure before publication");
                }));
        assertEquals("simulated failure before publication", failure.getMessage());
        assertEquals(RunRepository.Status.RUNNING, repository.find(record.runId()).orElseThrow().status());
        assertEquals(0, repository.resultCount(record.runId()));
    }

    @Test
    void publishesAndExplainsCoordinatesLargerThanABtreeEntry() throws IOException {
        assertLongCoordinatePublishes();
    }

    @Test
    void migratingLegacyIndexesPreservesExistingEvidenceAndAcceptsLongCoordinates() throws SQLException, IOException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE INDEX idx_line_target ON allocation_line (run_id, target_key)");
            statement.execute("CREATE INDEX idx_line_pool ON allocation_line (run_id, stage_id, rule_id, pool_key)");
            statement.execute("DROP INDEX idx_line_target_hash, idx_line_pool_hash, idx_line_stage_rule");
        }

        writeInputs("P1", "10.00");
        String oldRun;
        try (var service = service()) {
            oldRun = service.submit(command("historic-period")).runId();
            assertEquals("10.00", service.await(oldRun, Duration.ofSeconds(15)).conservation().output().format());
        }

        applySql(Path.of("..", "ddl", "migrations", "003-postgres-long-coordinates.sql"));
        try (var service = service()) {
            var result = service.result(oldRun, 1, 10);
            assertEquals(2, result.total());
            assertEquals("10.00", result.conservation().output().format());
            assertEquals("5.00", result.lines().getFirst().amount().format());
        }
        assertLongCoordinatePublishes();
    }

    private void assertLongCoordinatePublishes() throws IOException {
        byte[] bytes = new byte[6_000];
        new Random(7).nextBytes(bytes);
        String plant = "成本中心📈" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        writeInputs(plant, "0.01");
        try (var service = service()) {
            String runId = service.submit(command(null)).runId();
            var result = service.await(runId, Duration.ofSeconds(15));
            assertEquals("0.01", result.conservation().output().format());
            assertEquals(plant, result.lines().getFirst().coord().get("plant"));
            var steps = service.explain(runId, Map.of("plant", plant, "account", "A1")).steps();
            assertEquals(1, steps.size());
            var step = steps.getFirst();
            assertTrue(step.gotResidual());
            assertEquals(0, step.remainderRank());
            assertFalse(step.poolKey().isEmpty());
            assertEquals(1, repository.linesForPool(runId, step.stageId(), step.ruleId(), step.poolKey()).size());
        }
    }

    private void writeInputs(String plant, String amount) throws IOException {
        Files.writeString(directory.resolve("rule.json"), JdbcServiceTest.RULE);
        Files.writeString(directory.resolve("amounts.csv"), "plant,account,amount\n" + plant + ",SRC," + amount + "\n");
        Files.writeString(directory.resolve("drivers.csv"), "plant,account,weight\n"
                + plant + ",A1,1\n" + plant + ",A2,1\n");
    }

    private RunCommand command(String key) {
        return RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                .idempotencyKey(key).build();
    }

    private DefaultAllocationTemplate service() {
        return new DefaultAllocationTemplate(new JdbcRunRepository(dataSource), new DirectoryRuleResolver(directory),
                directory.resolve("work"));
    }

    private void applySql(Path file) throws IOException, SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : SchemaFixture.statements(Files.readString(file))) {
                statement.execute(sql);
            }
        }
    }

    private static PGSimpleDataSource dataSource() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getProperty("postgres.url"));
        source.setUser(System.getProperty("postgres.user", "postgres"));
        source.setPassword(System.getProperty("postgres.password", ""));
        return source;
    }

    private static RunRepository.RunRecord running(String runId, String key) {
        return new RunRepository.RunRecord(runId, "rule", "rule-sha", null, key, "request-sha", 2,
                RunRepository.Status.RUNNING, 0, 0, 0, 0, null, null, 0, null);
    }
}
