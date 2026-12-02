package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for the JDBC adapter, run against the shipped schema.
 *
 * <p>What is asserted here is not "the SQL executes" but the three properties the service relies on:
 * a duplicate idempotency key is refused by the database, a finished run cannot be rewritten, and
 * evidence is written exactly once. Every one of those is a correctness requirement that a passing
 * happy-path test would miss.
 *
 * <p>SQLite stands in for MySQL and PostgreSQL because it is the only server available offline. The SQL
 * used is the portable subset (no vendor upserts, no RETURNING), and the vendor-specific parts — how a
 * uniqueness violation is reported — are isolated in one method on the adapter.
 */
class JdbcRunRepositoryTest {

    @TempDir
    Path directory;

    private DataSource dataSource;
    private JdbcRunRepository repository;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        dataSource = SchemaFixture.freshDatabase(directory);
        repository = new JdbcRunRepository(dataSource, "1.0.0-test");
    }

    // ---------------------------------------------------------------- runs

    @Test
    void roundTripsEveryColumnIncludingTheSignedExtremes() {
        RunRepository.RunRecord written = run("01RUN", null, Long.MIN_VALUE, Long.MAX_VALUE);

        repository.insert(written);

        RunRepository.RunRecord read = repository.find("01RUN").orElseThrow();
        assertEquals(written, read);
        assertEquals(Long.MIN_VALUE, read.inputAmount());
        assertEquals(Long.MAX_VALUE, read.outputAmount());
        assertEquals(1_700_000_001_000L, read.finishedAtEpochMs());
    }

    @Test
    void keepsAMissingFinishTimeMissing() {
        RunRepository.RunRecord pending = new RunRepository.RunRecord("01PENDING", "rule", "sha", null, null, "req", 2,
                RunRepository.Status.PENDING, 0L, 0L, 0, 0L, null, null, 1_700_000_000_000L, null);

        repository.insert(pending);

        assertNull(repository.find("01PENDING").orElseThrow().finishedAtEpochMs());
    }

    @Test
    void recordsAFailureAndItsCode() {
        RunRepository.RunRecord pending = new RunRepository.RunRecord("01FAILED", "rule", "sha", null, null, "req", 2,
                RunRepository.Status.PENDING, 5L, 0L, 0, 0L, null, null, 1_700_000_000_000L, null);
        repository.insert(pending);

        repository.update(pending.failed("ALLOC_004", "no eligible drivers", 1_700_000_002_000L));

        RunRepository.RunRecord read = repository.find("01FAILED").orElseThrow();
        assertEquals(RunRepository.Status.FAILED, read.status());
        assertEquals("ALLOC_004", read.failureCode());
        assertEquals("no eligible drivers", read.failureMessage());
        assertEquals(1_700_000_002_000L, read.finishedAtEpochMs());
    }

    @Test
    void refusesASecondRunWithTheSameIdempotencyKey() {
        repository.insert(run("01A", "2026-01", 1L, 1L));

        AllocationException e = assertThrows(AllocationException.class,
                () -> repository.insert(run("01B", "2026-01", 1L, 1L)));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
        assertEquals("01A", repository.findByIdempotencyKey("2026-01").orElseThrow().runId());
    }

    @Test
    void treatsAbsentKeyAsAbsentRatherThanAsAValue() {
        repository.insert(run("01A", null, 1L, 1L));
        repository.insert(run("01B", null, 1L, 1L));

        assertTrue(repository.findByIdempotencyKey(null).isEmpty());
        assertTrue(repository.find("01A").isPresent());
        assertTrue(repository.find("01B").isPresent());
    }

    @Test
    void refusesToRewriteARunThatAlreadyFinished() {
        RunRepository.RunRecord pending = new RunRepository.RunRecord("01T", "rule", "sha", null, null, "req", 2,
                RunRepository.Status.PENDING, 0L, 0L, 0, 0L, null, null, 1_700_000_000_000L, null);
        repository.insert(pending);
        repository.update(pending.published(100L, 100L, 1, 2L, 1_700_000_001_000L));

        AllocationException e = assertThrows(AllocationException.class,
                () -> repository.update(pending.failed("ALLOC_009", "second opinion", 1_700_000_002_000L)));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
        RunRepository.RunRecord read = repository.find("01T").orElseThrow();
        assertEquals(RunRepository.Status.PUBLISHED, read.status());
        assertNull(read.failureCode(), "a finished run must keep the numbers it was published with");
    }

    @Test
    void rejectsAnUpdateForARunThatDoesNotExist() {
        AllocationException e = assertThrows(AllocationException.class,
                () -> repository.update(run("01MISSING", null, 0L, 0L)));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
    }

    // ---------------------------------------------------------------- evidence

    @Test
    void writesAndReadsPoolEvidenceInCanonicalOrder() {
        repository.insert(run("01P", null, 0L, 0L));

        List<RunRepository.PoolRecord> pools = List.of(
                new RunRepository.PoolRecord("st2", "[\"P1\"]", 10L, 10L, 2),
                new RunRepository.PoolRecord("st1", "[\"P2\"]", 30L, 30L, 1),
                new RunRepository.PoolRecord("st1", "[\"P1\"]", 20L, 20L, 3));
        repository.savePools("01P", pools);

        assertEquals(List.of(
                        new RunRepository.PoolRecord("st1", "[\"P1\"]", 20L, 20L, 3),
                        new RunRepository.PoolRecord("st1", "[\"P2\"]", 30L, 30L, 1),
                        new RunRepository.PoolRecord("st2", "[\"P1\"]", 10L, 10L, 2)),
                repository.pools("01P"));
    }

    @Test
    void ledgerComesBackInEmissionOrder() {
        repository.insert(run("01L", null, 0L, 0L));
        List<RunSink.LedgerLine> lines = List.of(
                new RunSink.LedgerLine("st1", "r1", "[\"P1\"]", "[\"P1\",\"A2\"]", "row-2", 100L, 100L, 1L, 2L, 50L),
                new RunSink.LedgerLine("st1", "r1", "[\"P1\"]", "[\"P1\",\"A1\"]", "row-1", 100L, 100L, 1L, 2L, 50L));

        repository.saveLines("01L", lines);

        assertEquals(lines, repository.lines("01L"));
    }

    @Test
    void coordinatesSurviveTheRoundTripThroughOneColumn() {
        repository.insert(run("01C", null, 0L, 0L));
        // The awkward cases: a comma, a double quote, a newline, a non-BMP character, and an empty member.
        Coord coord = new Coord(new String[]{"P,1", "say \"hi\"", "line\nbreak", "𝄞", ""});
        repository.saveResults("01C", List.of(new RunSink.ResultLine("st1", "row-1", coord, 12_345L)));

        RunSink.ResultLine read = repository.results("01C", 0, 10).get(0);

        assertEquals(coord.key(), read.coord().key());
        assertEquals("line\nbreak", read.coord().member(2));
        assertEquals("𝄞", read.coord().member(3));
        assertEquals(12_345L, read.amount());
    }

    @Test
    void pagingCoversEveryRowExactlyOnce() {
        repository.insert(run("01R", null, 0L, 0L));
        List<RunSink.ResultLine> all = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            all.add(new RunSink.ResultLine("st1", "row-" + i, new Coord(new String[]{"P1", "A" + i}), i));
        }
        repository.saveResults("01R", all);

        assertEquals(25, repository.resultCount("01R"));
        List<RunSink.ResultLine> collected = new ArrayList<>();
        for (int offset = 0; offset < 25; offset += 7) {
            collected.addAll(repository.results("01R", offset, 7));
        }

        assertEquals(all, collected);
        assertTrue(repository.results("01R", 25, 7).isEmpty());
        assertTrue(repository.results("01R", 0, 0).isEmpty());
    }

    @Test
    void refusesToAppendEvidenceToARunThatAlreadyHasIt() {
        repository.insert(run("01D", null, 0L, 0L));
        List<RunSink.ResultLine> once = List.of(
                new RunSink.ResultLine("st1", "row-1", new Coord(new String[]{"P1", "A1"}), 1L));
        repository.saveResults("01D", once);

        AllocationException e = assertThrows(AllocationException.class,
                () -> repository.saveResults("01D", once));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
        assertEquals(1, repository.resultCount("01D"));
    }

    @Test
    void reportsACorruptStoredCoordinateAsAnEngineFault() throws SQLException {
        repository.insert(run("01X", null, 0L, 0L));
        repository.saveResults("01X", List.of(
                new RunSink.ResultLine("st1", "row-1", new Coord(new String[]{"P1", "A1"}), 1L)));
        execute("UPDATE allocation_result SET coordinate = '[1,2]' WHERE run_id = '01X'");

        AllocationException e = assertThrows(AllocationException.class, () -> repository.results("01X", 0, 10));

        assertEquals(ErrorCode.INTERNAL, e.code());
        assertTrue(e.getMessage().contains("coordinate"), e.getMessage());
    }

    @Test
    void committedEvidenceBecomesVisible() {
        repository.insert(run("01W", null, 0L, 0L));

        RunRepository.EvidenceWriter writer = repository.openEvidence("01W");
        writer.pool(new RunRepository.PoolRecord("st1", "[\"P1\"]", 100L, 100L, 2));
        writer.result(new RunSink.ResultLine("st1", "row-1", new Coord(new String[]{"P1", "A1"}), 60L));
        writer.commit();
        writer.close();

        assertEquals(1, repository.pools("01W").size());
        assertEquals(1, repository.resultCount("01W"));
    }

    @Test
    void uncommittedEvidenceIsDiscardedRatherThanLeftHalfWritten() {
        repository.insert(run("01DISCARD", null, 0L, 0L));

        RunRepository.EvidenceWriter writer = repository.openEvidence("01DISCARD");
        writer.pool(new RunRepository.PoolRecord("st1", "[\"P1\"]", 100L, 100L, 2));
        writer.result(new RunSink.ResultLine("st1", "row-1", new Coord(new String[]{"P1", "A1"}), 60L));
        // No commit: this is what a run that failed mid-stage looks like.
        writer.close();

        assertEquals(0, repository.pools("01DISCARD").size(),
                "a failed run must not leave evidence that looks like an answer");
        assertEquals(0, repository.resultCount("01DISCARD"));
    }

    @Test
    void lostCommitAcknowledgementKeepsThePublishedCountAnchorsAndProvenanceStatus() throws SQLException {
        var run = state("01KEEP", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var expected = run.published(2_101, 2_101, 1, 2_101, 1_700_000_001_000L);
        var commits = new AtomicInteger();
        var acknowledgementLost = new AtomicBoolean();
        DataSource lossyDatabase = wrapConnections(connection -> interceptConnection(connection, (proxy, call, args) -> {
            if (call.getName().equals("prepareStatement") && args[0] instanceof String sql
                    && sql.contains("result_count = (SELECT COUNT(*)")) {
                throw new AssertionError("fresh, verified publication should not recount results");
            }
            Object response = invoke(connection, call, args);
            if (call.getName().equals("commit") && commits.incrementAndGet() == 3) {
                acknowledgementLost.set(true);
                throw new SQLException("commit reply lost", "08006");
            }
            return response;
        }));
        var lossyRepository = new JdbcRunRepository(lossyDatabase, TenantProvider.none(), true);
        var published = lossyRepository.writeAndPublish(run.runId(), writer -> {
            writer.beginProvenanceCapture();
            writeUnitResults(writer, 2_101);
            return expected;
        });

        assertTrue(acknowledgementLost.get());
        assertEquals(expected, published);
        assertEquals(expected, repository.find(run.runId()).orElseThrow());
        assertEquals(2_101, repository.resultCount(run.runId()));
        assertEquals(List.of(1024L, 2048L), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals("row-2048", repository.resultsAtOffset(run.runId(), 2048, 1).getFirst().rowId());
        assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED,
                repository.provenanceCaptureStatus(run.runId()));
    }

    @Test
    void driverWithoutIndividualBatchCountsReusesOneQueryForBothRanges() throws SQLException {
        var run = state("01NOINFO", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var countPreparations = new AtomicInteger();
        var countClosures = new AtomicInteger();
        var ranges = new ArrayList<List<Long>>();
        DataSource opaqueDatabase = wrapConnections(connection -> interceptConnection(connection, (proxy, call, args) -> {
            Object response = invoke(connection, call, args);
            if (call.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                if (sql.contains("result_count = (SELECT COUNT(*)")) {
                    throw new AssertionError("verified checkpoints should avoid a full result recount");
                }
                if (sql.contains("SELECT COUNT(*) FROM allocation_")) {
                    assertTrue(sql.contains("FROM allocation_result WHERE run_id = ? AND seq > ? AND seq <= ?"));
                    assertTrue(sql.contains("FROM allocation_provenance WHERE run_id = ? AND seq > ? AND seq <= ?"));
                    countPreparations.incrementAndGet();
                    long[] bounds = new long[7];
                    return Proxy.newProxyInstance(JdbcRunRepositoryTest.class.getClassLoader(),
                            new Class<?>[]{PreparedStatement.class}, (statement, method, parameters) -> {
                                if (method.getName().equals("setLong")) {
                                    bounds[(int) parameters[0]] = (long) parameters[1];
                                } else if (method.getName().equals("executeQuery")) {
                                    ranges.add(List.of(bounds[2], bounds[3], bounds[5], bounds[6]));
                                } else if (method.getName().equals("close")) {
                                    countClosures.incrementAndGet();
                                }
                                return invoke(response, method, parameters);
                            });
                }
                if (sql.startsWith("INSERT INTO allocation_result ")
                        || sql.startsWith("INSERT INTO allocation_provenance\n")) {
                    return Proxy.newProxyInstance(JdbcRunRepositoryTest.class.getClassLoader(),
                            new Class<?>[]{PreparedStatement.class}, (statement, method, parameters) -> {
                                Object result = invoke(response, method, parameters);
                                if (method.getName().equals("executeBatch")) {
                                    Arrays.fill((int[]) result, Statement.SUCCESS_NO_INFO);
                                }
                                return result;
                            });
                }
            }
            return response;
        }));

        int rows = 34_001;
        new JdbcRunRepository(opaqueDatabase, TenantProvider.none(), true).writeAndPublish(run.runId(), writer -> {
            writer.beginProvenanceCapture();
            var coord = new Coord(new String[]{"P1", "A1"});
            for (int i = 0; i < rows; i++) {
                writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1));
                if (i < rows - 1) {
                    writer.membership(new RunSink.MembershipLine("st1", "pool", "source-" + i, 1));
                }
            }
            assertEquals(List.of(List.of(0L, 16_500L, 0L, 16_500L),
                    List.of(16_500L, 33_000L, 16_500L, 33_000L)), ranges);
            return run.published(rows, rows, 1, rows, 1_700_000_001_000L);
        });

        assertEquals(1, countPreparations.get());
        assertEquals(1, countClosures.get());
        assertEquals(3, ranges.size());
        assertEquals(List.of(33_000L, Long.MAX_VALUE, 33_000L, Long.MAX_VALUE), ranges.getLast());
        assertEquals(rows, repository.resultCount(run.runId()));
        assertEquals(rows / 1_024, JdbcServiceTest.anchorOffsets(dataSource, run.runId()).size());
        assertEquals("row-33792", repository.resultsAtOffset(run.runId(), 33_792, 1).getFirst().rowId());
        assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED,
                repository.provenanceCaptureStatus(run.runId()));
        assertEquals(List.of(new RunSink.MembershipLine("st1", "pool", "source-33999", 1)),
                repository.membershipsForPool(run.runId(), "st1", "pool", 33_999, 2).rows());
    }

    @Test
    void aSkippedInsertRecountsAndDiscardsIncorrectAnchors() throws SQLException {
        var run = state("01SKIP", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER skip_result BEFORE INSERT ON allocation_result
                    WHEN NEW.row_id = 'row-0' BEGIN SELECT RAISE(IGNORE); END
                    """);
        }

        repository.writeAndPublish(run.runId(), writer -> {
            writeUnitResults(writer, 17_101);
            return run.published(17_101, 17_101, 1, 17_101, 1_700_000_001_000L);
        });

        assertEquals(17_100, repository.resultCount(run.runId()));
        assertEquals(List.of(), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals("row-1025", repository.resultsAtOffset(run.runId(), 1024, 1).getFirst().rowId());
    }

    @Test
    void caughtBatchErrorStillPreventsPublication() throws SQLException {
        var run = state("01CAUGHT", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER reject_result BEFORE INSERT ON allocation_result
                    WHEN NEW.row_id = 'row-1500' BEGIN SELECT RAISE(ABORT, 'batch rejected'); END
                    """);
        }
        var caught = new java.util.concurrent.atomic.AtomicReference<AllocationException>();
        var rejected = assertThrows(AllocationException.class, () -> repository.writeAndPublish(run.runId(), writer -> {
            caught.set(assertThrows(AllocationException.class, () -> writeUnitResults(writer, 2_000)));
            return run.published(2_000, 2_000, 1, 2_000, 1_700_000_001_000L);
        }));

        assertEquals(caught.get(), rejected);
        assertEquals(run, repository.find(run.runId()).orElseThrow());
        assertEquals(0, repository.resultCount(run.runId()));
        assertEquals(List.of(), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
    }

    private static void writeUnitResults(RunRepository.EvidenceWriter writer, int rows) {
        var coord = new Coord(new String[]{"P1", "A1"});
        for (int i = 0; i < rows; i++) {
            writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1L));
        }
    }

    @Test
    void failedRollbackDiscardsEvidenceOnAFreshConnection() {
        var run = state("01ROLLBACK", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var commits = new AtomicInteger();
        var rollbackRejected = new AtomicBoolean();
        var faultyDatabase = wrapConnections(connection -> interceptConnection(connection, (proxy, call, args) -> {
            if (call.getName().equals("commit") && commits.incrementAndGet() == 2) {
                throw new SQLException("publication commit rejected", "08006");
            }
            if (call.getName().equals("rollback") && rollbackRejected.compareAndSet(false, true)) {
                throw new SQLException("rollback rejected", "08006");
            }
            return invoke(connection, call, args);
        }));
        var faultyRepository = new JdbcRunRepository(faultyDatabase);
        var coord = new Coord(new String[]{"P1", "A1"});

        assertThrows(AllocationException.class, () -> faultyRepository.writeAndPublish(run.runId(), writer -> {
            for (int i = 0; i < 1_005; i++) {
                writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1L));
            }
            return run.published(1_005L, 1_005L, 1, 1_005L, 1_700_000_001_000L);
        }));

        assertTrue(rollbackRejected.get());
        assertEquals(3, commits.get(), "one batch commit, one rejected publication, one cleanup commit");
        assertEquals(run, repository.find(run.runId()).orElseThrow());
        assertEquals(0, repository.resultCount(run.runId()));
    }

    @Test
    void discardsAlreadyFlushedAnchorsWhenPublicationFails() throws SQLException {
        var run = state("01FAILANCHOR", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var coord = new Coord(new String[]{"P1", "A1"});
        assertThrows(IllegalStateException.class, () -> repository.writeAndPublish(run.runId(), writer -> {
            for (int i = 0; i < 2_000; i++) {
                writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1L));
            }
            throw new IllegalStateException("stop before publication");
        }));
        assertEquals(List.of(), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals(0, repository.resultCount(run.runId()));
    }

    @Test
    void atomicallyPublishedRunsWithPreloadedResultsUsePhysicalOffsets() throws SQLException {
        var run = state("01PRELOAD", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var coord = new Coord(new String[]{"P1", "A1"});
        repository.saveResults(run.runId(), List.of(new RunSink.ResultLine("st1", "preloaded", coord, 1L)));

        repository.writeAndPublish(run.runId(), writer -> {
            writer.pool(new RunRepository.PoolRecord("st1", "pool", 1L, 1L, 1));
            for (int i = 0; i < 1_101; i++) {
                writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1L));
            }
            return run.published(1_102L, 1_102L, 1, 1_102L, 1_700_000_001_000L);
        });

        assertEquals(List.of(), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals(1_102, repository.resultCount(run.runId()));
        assertEquals("row-1023", repository.resultsAtOffset(run.runId(), 1024, 1).getFirst().rowId());
    }

    @Test
    void bulkImportIntoASequenceGapInvalidatesPublishedAnchors() throws SQLException {
        var run = state("01IMPORTINDEX", RunRepository.Status.RUNNING, 1_700_000_000_000L);
        repository.insert(run);
        var coord = new Coord(new String[]{"P1", "A1"});
        repository.writeAndPublish(run.runId(), writer -> {
            // The first result has sequence 2, so the bulk importer can occupy sequence 1.
            writer.pool(new RunRepository.PoolRecord("st1", "pool", 1L, 1L, 1));
            for (int i = 0; i < 1_101; i++) {
                writer.result(new RunSink.ResultLine("st1", "row-" + i, coord, 1L));
            }
            return run.published(1_101L, 1_101L, 1, 1_101L, 1_700_000_001_000L);
        });

        assertEquals(List.of(1024L), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals("row-1024", repository.resultsAtOffset(run.runId(), 1024, 1).getFirst().rowId());
        repository.saveResults(run.runId(), List.of(new RunSink.ResultLine("st1", "imported", coord, 1L)));
        assertEquals(List.of(), JdbcServiceTest.anchorOffsets(dataSource, run.runId()));
        assertEquals(1_102, repository.resultCount(run.runId()));
        assertEquals("row-1023", repository.resultsAtOffset(run.runId(), 1024, 1).getFirst().rowId());
    }

    private DataSource wrapConnections(Function<Connection, Connection> wrapper) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(dataSource, method, args);
                    return result instanceof Connection connection ? wrapper.apply(connection) : result;
                });
    }

    private static Connection interceptConnection(Connection connection, InvocationHandler handler) {
        return (Connection) Proxy.newProxyInstance(connection.getClass().getClassLoader(),
                new Class<?>[]{Connection.class}, handler);
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Test
    void evidenceSpanningSeveralBatchesKeepsOrderAndCount() {
        repository.insert(run("01BATCH", null, 0L, 0L));

        RunRepository.EvidenceWriter writer = repository.openEvidence("01BATCH");
        int rows = 2_500; // more than two batch flushes at 1000 rows
        for (int i = 0; i < rows; i++) {
            writer.result(new RunSink.ResultLine("st1", "row-" + i,
                    new Coord(new String[]{"P1", "A" + i}), i));
        }
        writer.commit();
        writer.close();

        assertEquals(rows, repository.resultCount("01BATCH"));
        List<RunSink.ResultLine> first = repository.results("01BATCH", 0, 3);
        assertEquals(List.of("row-0", "row-1", "row-2"),
                first.stream().map(RunSink.ResultLine::rowId).toList());
        List<RunSink.ResultLine> tail = repository.results("01BATCH", rows - 2, 2);
        assertEquals(List.of("row-2498", "row-2499"),
                tail.stream().map(RunSink.ResultLine::rowId).toList());
    }

    @Test
    void readingAnUnknownRunYieldsNothingRatherThanAnError() {
        Optional<RunRepository.RunRecord> none = repository.find("does-not-exist");

        assertTrue(none.isEmpty());
        assertEquals(List.of(), repository.pools("does-not-exist"));
        assertEquals(List.of(), repository.lines("does-not-exist"));
        assertEquals(0, repository.resultCount("does-not-exist"));
    }

    // ---------------------------------------------------------------- helpers

    private static RunRepository.RunRecord run(String runId, String key, long input, long output) {
        return new RunRepository.RunRecord(runId, "rule-α", "sha-rule", null, key, "sha-request", 2,
                RunRepository.Status.PUBLISHED, input, output, 3, 42L, null, null,
                1_700_000_000_000L, 1_700_000_001_000L);
    }

    /**
     * {@code byStatus} is what recovery uses to find rows nobody is working on, so the ordering and the
     * limit are part of the contract, not incidental: oldest first means a backlog is worked through in
     * the order it piled up, and a limit means one call cannot try to load a year of them.
     */
    @Test
    void listsRunsInAGivenStateOldestFirstAndHonoursTheLimit() {
        repository.insert(state("01OLD", RunRepository.Status.RUNNING, 1_000L));
        repository.insert(state("01NEWER", RunRepository.Status.RUNNING, 2_000L));
        repository.insert(state("01FINISHED", RunRepository.Status.PUBLISHED, 500L));
        repository.insert(state("01QUEUED", RunRepository.Status.PENDING, 1_500L));

        assertEquals(List.of("01OLD", "01NEWER"),
                repository.byStatus(RunRepository.Status.RUNNING, 10).stream()
                        .map(RunRepository.RunRecord::runId).toList());
        assertEquals(List.of("01OLD"),
                repository.byStatus(RunRepository.Status.RUNNING, 1).stream()
                        .map(RunRepository.RunRecord::runId).toList());
        assertEquals(List.of("01QUEUED"),
                repository.byStatus(RunRepository.Status.PENDING, 10).stream()
                        .map(RunRepository.RunRecord::runId).toList());
        assertEquals(List.of(), repository.byStatus(RunRepository.Status.FAILED, 10));
    }

    private static RunRepository.RunRecord state(String runId, RunRepository.Status status, long startedAt) {
        return new RunRepository.RunRecord(runId, "rule-α", "sha-rule", null, null, "sha-request", 2,
                status, 0L, 0L, 0, 0L, null, null, startedAt, null);
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
