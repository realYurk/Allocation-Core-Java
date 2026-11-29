package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test of the service against a real database.
 *
 * <p>The in-memory repository tests prove the service computes the right answer; this one proves the
 * answer survives the trip through SQL. They are different claims, and the second one is where
 * persistence bugs hide: a coordinate that loses its unicode on the way out, a paging query that
 * silently reorders, a run published before its rows committed.
 *
 * <p>Every assertion is made after reading back from the database, never from the object the service
 * happened to hold.
 */
class JdbcServiceTest {

    static final String RULE = """
            {
              "schema": "allocation-ir/2.0",
              "rounding_policy": "LARGEST_REMAINDER_IDENTITY",
              "name": "jdbc service test",
              "precision": 2,
              "dimensions": ["plant", "account"],
              "immutable_dimensions": [],
              "hierarchies": {},
              "datasets": {
                "amounts": {"amounts": "amounts.csv"},
                "drivers": {"drivers": "drivers.csv"}
              },
              "stages": [
                {
                  "id": "st1",
                  "inputs": [{"from": "amounts", "share": "1"}],
                  "source": {"grouping": {"plant": "AS_IS", "account": "TOTAL"}, "filters": {}},
                  "target": {"plant": {"mode": "SOURCE"}, "account": {"mode": "INCLUDE", "include": ["A1", "A2"]}},
                  "conservation_keys": ["plant"],
                  "allocations": [
                    {"id": "r1", "share": "1", "driver_dataset": "drivers", "weight_field": "weight"}
                  ]
                }
              ]
            }
            """;

    @TempDir
    Path directory;

    private JdbcRunRepository repository;
    private DefaultAllocationTemplate template;
    private DataSource database;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        Files.writeString(directory.resolve("rule.json"), RULE, StandardCharsets.UTF_8);
        amounts("P1,SRC,100.00\n");
        Files.writeString(directory.resolve("drivers.csv"), "plant,account,weight\nP1,A1,1\nP1,A2,1\n",
                StandardCharsets.UTF_8);
        database = SchemaFixture.freshDatabase(directory);
        repository = new JdbcRunRepository(database);
        template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"));
    }

    @AfterEach
    void tearDown() {
        template.close();
    }

    @Test
    void publishesResultsThatSurviveTheTripThroughSql() {
        String runId = submit();

        RunResult result = template.result(runId, 1, 10);

        assertEquals(2, result.total());
        assertEquals(2, result.lines().size());
        assertEquals(Map.of("plant", "P1", "account", "A1"), result.lines().get(0).coord());
        assertEquals("50.00", result.lines().get(0).amount().format());
        assertEquals("50.00", result.lines().get(1).amount().format());
        assertTrue(result.conservation().balanced());
        assertEquals("100.00", result.conservation().input().format());
    }

    @Test
    void readsSparseResultSequencesByRowPositionAndReconcilesEveryRowOnce() throws IOException, SQLException {
        assertSparseResultPages(directory, repository, database);
    }

    @Test
    void recoversOnlyTheUnpublishedEvidence() {
        RunRecoveryTest.assertRecoveryRemovesStagedEvidence(repository);
    }

    @Test
    void recoveryRollsBackTheStatusIfEvidenceCleanupFails() throws SQLException {
        var run = RunRecoveryTest.recoveryRecord("recover-retry", 1);
        repository.insert(run);
        RunRecoveryTest.writeRecoveryEvidence(repository, run.runId());
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER block_recovery BEFORE DELETE ON allocation_pool
                    BEGIN SELECT RAISE(ABORT, 'recovery test'); END
                    """);
        }

        assertThrows(AllocationException.class, () -> RunRecovery.abandonAllInterrupted(repository, 2));
        assertEquals(RunRepository.Status.RUNNING, repository.find(run.runId()).orElseThrow().status());
        assertEquals(1, repository.resultCount(run.runId()));
        assertEquals(1, repository.lines(run.runId()).size());

        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER block_recovery");
        }
        assertEquals(1, RunRecovery.abandonAllInterrupted(repository, 2));
        assertEquals(0, repository.resultCount(run.runId()));
    }

    static void assertSparseResultPages(Path folder, JdbcRunRepository store, DataSource dataSource)
            throws IOException, SQLException {
        Files.writeString(folder.resolve("rule.json"), RULE);
        var amounts = new StringBuilder("plant,account,amount\n");
        var drivers = new StringBuilder("plant,account,weight\n");
        var reference = new StringBuilder("plant,account,amount\n");
        for (int i = 10000; i < 13000; i++) {
            amounts.append("P").append(i).append(",SRC,2.00\n");
            for (String account : List.of("A1", "A2")) {
                String key = "P" + i + "," + account;
                drivers.append(key).append(",1\n");
                reference.append(key).append(",1.00\n");
            }
        }
        Files.writeString(folder.resolve("amounts.csv"), amounts);
        Files.writeString(folder.resolve("drivers.csv"), drivers);
        Path expected = folder.resolve("expected.csv");
        Files.writeString(expected, reference);
        try (var engine = new DefaultAllocationTemplate(store, new DirectoryRuleResolver(folder),
                folder.resolve("work"))) {
            var run = engine.submit(RunCommand.builder().ruleCode("rule")
                    .source(new AmountSource.Csv(folder)).build());
            engine.await(run.runId(), Duration.ofSeconds(30));

            assertEquals(6_000L, storedResultCount(dataSource, run.runId()));
            assertEquals(List.of(1024L, 2048L, 3072L, 4096L, 5120L), anchorOffsets(dataSource, run.runId()));
            assertEquals("P10000", engine.result(run.runId(), 1, 2).lines().getFirst().coord().get("plant"));
            assertEquals("P10001", engine.result(run.runId(), 2, 2).lines().getFirst().coord().get("plant"));
            assertEquals("P12999", engine.result(run.runId(), 3000, 2).lines().getFirst().coord().get("plant"));
            assertTrue(engine.result(run.runId(), 1_073_741_825, 2).lines().isEmpty());
            var summary = engine.reconcile(new ReconcileCommand(run.runId(), expected, null, null)).summary();
            assertEquals("MATCH", summary.status());
            assertEquals(6_000, summary.actualRows());
            assertEquals(6_000, summary.matched());
            assertEquals(0, summary.actualDuplicateRows());

            var acrossAnchor = store.resultsAtOffset(run.runId(), 1023, 3);
            assertEquals(List.of("P10511", "P10512", "P10512"),
                    acrossAnchor.stream().map(line -> line.coord().member(0)).toList());
            var indexedPage = store.resultsAtOffset(run.runId(), 1024, 3);
            assertEquals(List.of("A1", "A2", "A1"), indexedPage.stream().map(line -> line.coord().member(1)).toList());
            assertEquals(List.of("P10512", "P10512", "P10513"),
                    indexedPage.stream().map(line -> line.coord().member(0)).toList());

            var duplicate = assertThrows(AllocationException.class, () -> store.saveResults(run.runId(),
                    List.of(new RunSink.ResultLine("st1", "duplicate", new Coord(new String[]{"P0", "A1"}), 1L))));
            assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, duplicate.code());
            assertEquals(List.of(1024L, 2048L, 3072L, 4096L, 5120L), anchorOffsets(dataSource, run.runId()));
            assertEquals(6_000, store.resultCount(run.runId()));
            assertEquals(indexedPage, store.resultsAtOffset(run.runId(), 1024, 3));
            assertTrue(store.resultsAtOffset(run.runId(), Long.MAX_VALUE, 3).isEmpty());
        }
    }

    @Test
    void migratedLedgerKeepsTheAwardButMarksAnUnknownHistoricalRank() throws SQLException, IOException {
        amounts("P1,SRC,-0.01\n");
        String runId = submit();
        var target = Map.of("plant", "P1", "account", "A1");
        assertEquals(0, template.explain(runId, target).steps().getFirst().remainderRank());
        assertTrue(template.explain(runId, target).steps().getFirst().gotResidual());

        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE allocation_line DROP COLUMN settlement_order");
            Path migration = Path.of("..", "ddl", "migrations", "001-settlement-order.sql");
            for (String sql : SchemaFixture.statements(Files.readString(migration))) {
                statement.execute(sql);
            }
        }
        var step = template.explain(runId, target).steps().getFirst();
        assertEquals(-1, step.remainderRank());
        assertTrue(step.gotResidual());
        assertEquals("-0.01", step.allocatedAmount().format());
    }

    @Test
    void reportsTheRunAsPublishedWithItsPoolEvidence() {
        String runId = submit();

        RunView view = template.status(runId);

        assertEquals(RunRepository.Status.PUBLISHED, view.status());
        assertEquals(1, view.progress().totalPools());
        assertEquals(1, view.progress().pools());
        assertEquals(2L, view.progress().rows());
        assertEquals(1, repository.pools(runId).size());
        assertEquals(100_00L, repository.pools(runId).get(0).inputAmount());
    }

    @Test
    void explainReconstructsTheDecisionFromTheStoredLedger() {
        String runId = submit();

        Explain explain = template.explain(runId, Map.of("plant", "P1", "account", "A1"));

        assertEquals(1, explain.steps().size());
        Explain.Step step = explain.steps().get(0);
        assertEquals("st1", step.stageId());
        assertEquals("r1", step.ruleId());
        assertEquals("100.00", step.poolAmount().format());
        assertEquals("100.00", step.shareAmount().format());
        assertEquals(1_000_000L, step.weight());
        assertEquals(2_000_000L, step.denominator());
        assertEquals("50.00", step.allocatedAmount().format());
    }

    @Test
    void replayingAnIdempotencyKeyReturnsTheOriginalRunWithoutRecalculating() {
        String key = "2026-01-close";
        RunCommand command = RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                .idempotencyKey(key).build();

        AllocationTemplate.SubmitResult first = template.submit(command);
        template.await(first.runId(), Duration.ofSeconds(10));
        AllocationTemplate.SubmitResult second = template.submit(command);

        assertEquals(first.runId(), second.runId());
        assertFalse(first.idempotentReplay());
        assertTrue(second.idempotentReplay(), "the second submission must be answered by the first run");
        assertEquals(2, repository.resultCount(first.runId()));
    }

    @Test
    void aKeyedMemoryRequestReplaysAfterReopeningTheService() {
        var source = new AmountSource.InMemory(List.of(
                new AmountRow(Map.of("plant", "P1", "account", "includes,=\nseparators"), Money.parse("100.00", 2))));
        var command = new RunCommand("rule", source, "memory-after-restart", RunCommand.Options.defaults());
        var first = template.submit(command);
        var expected = template.await(first.runId(), Duration.ofSeconds(10)).conservation();
        template.close();

        var reopened = new JdbcRunRepository(database);
        try (var restarted = new DefaultAllocationTemplate(reopened, new DirectoryRuleResolver(directory),
                directory.resolve("work"))) {
            var retry = new RunCommand("rule", source, command.idempotencyKey(), new RunCommand.Options(4, true, false, 1));
            var replay = restarted.submit(retry);
            assertTrue(replay.idempotentReplay());
            assertEquals(first.runId(), replay.runId());
            assertEquals(expected, restarted.result(replay.runId(), 1, 10).conservation());
        }
    }

    @Test
    void sameKeyWithDifferentFileContentIsAConflictRatherThanASilentReuse() throws IOException {
        RunCommand command = RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                .idempotencyKey("k").build();
        // Wait for the first run to finish before touching the file: otherwise the assertion could pass
        // or fail depending on whether the reader had already opened it.
        awaitTerminal(template.submit(command).runId());

        amounts("P1,SRC,200.00\n");

        AllocationException e = assertThrows(AllocationException.class, () -> template.submit(command));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code(),
                "a re-exported file is different input, so the key must not replay the old answer");
    }

    @Test
    void reusingAKeyOnUnchangedInputReplaysInsteadOfConflicting() throws IOException {
        RunCommand command = RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                .idempotencyKey("k").build();
        String first = template.submit(command).runId();
        awaitTerminal(first);

        // Rewriting the same bytes is not a different request; this is the case a content digest must
        // still treat as a replay, which a naive timestamp or size comparison would get wrong.
        amounts("P1,SRC,100.00\n");

        AllocationTemplate.SubmitResult second = template.submit(command);
        assertEquals(first, second.runId());
        assertTrue(second.idempotentReplay());
    }

    @Test
    void aFailedRunIsRecordedWithItsCodeAndPublishesNothing() throws IOException {
        // P2 has no driver rows, so the pool has no eligible target: the run must fail, not answer zero.
        amounts("P2,SRC,100.00\n");

        String runId = submit();

        RunRepository.RunRecord record = repository.find(runId).orElseThrow();
        assertEquals(RunRepository.Status.FAILED, record.status());
        assertEquals(ErrorCode.NO_ELIGIBLE_DRIVERS.code(), record.failureCode());
        assertEquals(0, repository.resultCount(runId));

        AllocationException e = assertThrows(AllocationException.class, () -> template.result(runId, 1, 10));
        assertEquals(ErrorCode.RESULT_NOT_PUBLISHED, e.code());
    }

    @Test
    void publicationFailureDiscardsEarlierCommittedBatches() throws IOException, SQLException {
        StringBuilder costs = new StringBuilder();
        StringBuilder weights = new StringBuilder("plant,account,weight\n");
        for (int i = 0; i < 251; i++) {
            costs.append("P").append(i).append(",SRC,100.00\n");
            weights.append("P").append(i).append(",A1,1\n").append("P").append(i).append(",A2,1\n");
        }
        amounts(costs.toString());
        Files.writeString(directory.resolve("drivers.csv"), weights);
        executeSql("""
                CREATE TRIGGER reject_publication BEFORE UPDATE OF status ON allocation_run
                WHEN NEW.status = 'PUBLISHED'
                BEGIN SELECT RAISE(ABORT, 'forced publication failure'); END
                """);

        String runId = submit();

        assertEquals(RunRepository.Status.FAILED, template.status(runId).status());
        assertEquals(ErrorCode.INTERNAL.code(), template.status(runId).failureCode());
        assertTrue(repository.pools(runId).isEmpty());
        assertTrue(repository.lines(runId).isEmpty());
        assertEquals(0, repository.resultCount(runId));
        assertNull(storedResultCount(database, runId));
    }

    @Test
    void failingToOpenTheEvidenceWriterStillRecordsFailure() throws SQLException {
        executeSql("DROP TABLE allocation_line");

        String runId = submit();

        assertEquals(RunRepository.Status.FAILED, template.status(runId).status());
        assertEquals(ErrorCode.INTERNAL.code(), template.status(runId).failureCode());
    }

    private void executeSql(String sql) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    void pagingBeyondTheEndIsEmptyRatherThanAnError() {
        String runId = submit();

        assertTrue(template.result(runId, 2, 10).lines().isEmpty());
        assertEquals(2, template.result(runId, 2, 10).total());
    }

    @Test
    void publishedCountDistinguishesStoredRowsFromProducedRows() throws SQLException {
        String retained = submit();
        String discarded = submitWithoutDetails();

        assertEquals(2L, storedResultCount(database, retained));
        assertEquals(0L, storedResultCount(database, discarded));
        assertEquals(2L, template.status(discarded).progress().rows());
        assertEquals(0, template.result(discarded, 1, 10).total());
        assertTrue(template.result(discarded, 1, 10).lines().isEmpty());
    }

    @Test
    void migrationLeavesHistoricCountsUnknownAndReadsTheActualRows() throws IOException, SQLException {
        String retained = submit();
        String discarded = submitWithoutDetails();
        executeSql("ALTER TABLE allocation_run DROP COLUMN result_count");
        Path migration = Path.of("..", "ddl", "migrations", "004-jdbc-result-count.sql");
        for (String sql : SchemaFixture.statements(Files.readString(migration))) {
            executeSql(sql);
        }

        assertEquals(2, template.result(retained, 1, 10).total());
        assertEquals(2, template.result(retained, 3, 10).total());
        assertEquals(0, template.result(discarded, 1, 10).total());
        assertEquals(2L, template.status(discarded).progress().rows());
        assertNull(storedResultCount(database, retained));
        assertNull(storedResultCount(database, discarded));
    }

    @Test
    void successfulBulkImportInvalidatesThePublishedCountInTheSameTransaction() throws SQLException {
        String runId = submitWithoutDetails();
        assertEquals(0L, storedResultCount(database, runId));

        var imported = new RunSink.ResultLine("st1", "imported", new Coord(new String[]{"P1", "A1"}), 50_00L);
        repository.saveResults(runId, List.of(imported));

        assertNull(storedResultCount(database, runId));
        RunResult result = template.result(runId, 1, 10);
        assertEquals(1, result.total());
        assertEquals("50.00", result.lines().getFirst().amount().format());
    }

    @Test
    void streamingImportAlsoInvalidatesThePublishedCount() throws SQLException {
        String runId = submitWithoutDetails();
        assertEquals(0L, storedResultCount(database, runId));
        try (var writer = repository.openEvidence(runId)) {
            writer.result(new RunSink.ResultLine("st1", "imported",
                    new Coord(new String[]{"P1", "A1"}), 50_00L));
            writer.commit();
        }
        assertNull(storedResultCount(database, runId));
        assertEquals(1, template.result(runId, 1, 10).total());
    }

    static List<Long> anchorOffsets(DataSource dataSource, String runId) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT row_offset FROM allocation_result_anchor WHERE run_id = ? ORDER BY row_offset")) {
            statement.setString(1, runId);
            try (var rows = statement.executeQuery()) {
                List<Long> offsets = new ArrayList<>();
                while (rows.next()) {
                    offsets.add(rows.getLong(1));
                }
                return offsets;
            }
        }
    }

    private static Long storedResultCount(DataSource dataSource, String runId) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("SELECT result_count FROM allocation_run WHERE run_id = ?")) {
            statement.setString(1, runId);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next(), "missing run " + runId);
                long count = result.getLong(1);
                return result.wasNull() ? null : count;
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Submits a run over the files currently on disk and waits for it to reach a terminal state. */
    private String submit() {
        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .build());
        return awaitTerminal(submitted.runId());
    }

    private String submitWithoutDetails() {
        var submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .options(new RunCommand.Options(1, false, false))
                .build());
        return awaitTerminal(submitted.runId());
    }

    /**
     * Waits for a terminal status without going through {@code await}, which returns a result and
     * therefore throws for a failed run. A test that wants to inspect a failure needs the record.
     */
    private String awaitTerminal(String runId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            RunRepository.Status status = repository.find(runId).orElseThrow().status();
            if (status.terminal()) {
                return runId;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("run " + runId + " did not finish within ten seconds");
    }

    private void amounts(String body) throws IOException {
        Files.writeString(directory.resolve("amounts.csv"), "plant,account,amount\n" + body,
                StandardCharsets.UTF_8);
    }
}
