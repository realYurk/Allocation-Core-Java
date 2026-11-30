package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.io.CsvReader;
import io.allocation.kernel.money.Decimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcProvenanceTest {

    private static final Path CORPUS = Path.of("..", "allocation-conformance", "src", "test", "resources",
            "corpus", "stage-merge");

    @Test
    void tracesAMergedResultBackToFrozenSourceEvidence(@TempDir Path directory) throws IOException, SQLException {
        assertGoldenTrace(SchemaFixture.freshDatabase(directory), directory);
    }

    @Test
    void batchesRollBackAndRecoveryCleansStagedProvenance(@TempDir Path directory) throws IOException, SQLException {
        assertCleanup(SchemaFixture.freshDatabase(directory));
    }

    static void assertGoldenTrace(DataSource database, Path work) throws IOException {
        var repository = new JdbcRunRepository(database, () -> "provenance-acme", true);
        var reader = new JdbcRunRepository(database, () -> "provenance-acme");
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(CORPUS), work)) {
            var run = template.submit(RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(CORPUS))
                    .idempotencyKey("merge-audit").build());
            template.await(run.runId(), Duration.ofSeconds(20));

            String child = reader.results(run.runId(), 0, 1).getFirst().rowId();
            assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED,
                    reader.provenanceCaptureStatus(run.runId()));
            assertTrue(reader.lineageForChild(run.runId(), "unmatched-child", 0, 1).rows().isEmpty());
            var edges = goldenRows("lineage_links.csv").stream().filter(row -> child.equals(row.get(3)))
                    .map(row -> new RunSink.LineageLine(row.get(0), row.get(1), row.get(2), row.get(3),
                            Decimal.parseScaled(row.get(4), 2))).toList();
            assertEquals(1, edges.size());
            assertEquals(new JdbcRunRepository.ProvenancePage<>(edges, null),
                    reader.lineageForChild(run.runId(), child, 0, 1));

            var decision = reader.lines(run.runId()).stream()
                    .filter(line -> line.targetRowId().equals(edges.getFirst().parentRowId())).findFirst().orElseThrow();
            var sources = goldenRows("source_to_pool.csv").stream()
                    .filter(row -> decision.stage().equals(row.get(0)) && decision.pool().equals(row.get(1)))
                    .map(row -> new RunSink.MembershipLine(row.get(0), row.get(1), row.get(2),
                            Decimal.parseScaled(row.get(3), 2))).toList();
            assertEquals(2, sources.size());
            var first = reader.membershipsForPool(run.runId(), decision.stage(), decision.pool(), 0, 1);
            assertEquals(List.of(sources.getFirst()), first.rows());
            assertNotNull(first.nextSequence());
            var second = reader.membershipsForPool(run.runId(), decision.stage(), decision.pool(),
                    first.nextSequence(), 1);
            assertEquals(List.of(sources.getLast()), second.rows());
            assertNull(second.nextSequence());

            var otherTenant = new JdbcRunRepository(database, () -> "provenance-other", true);
            assertEquals(ErrorCode.RUN_NOT_FOUND, assertThrows(AllocationException.class,
                    () -> otherTenant.lineageForChild(run.runId(), child, 0, 1)).code());
            assertEquals(ErrorCode.RUN_NOT_FOUND, assertThrows(AllocationException.class,
                    () -> otherTenant.provenanceCaptureStatus(run.runId())).code());
            var replay = template.submit(RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(CORPUS))
                    .idempotencyKey("merge-audit").build());
            assertTrue(replay.idempotentReplay());
            assertEquals(run.runId(), replay.runId());
            assertEquals(first, reader.membershipsForPool(run.runId(), decision.stage(), decision.pool(), 0, 1));

            var withoutDetails = template.submit(RunCommand.builder().ruleCode("rule")
                    .source(new AmountSource.Csv(CORPUS)).options(new RunCommand.Options(1, false, false)).build());
            template.await(withoutDetails.runId(), Duration.ofSeconds(20));
            assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.UNCONFIRMED,
                    reader.provenanceCaptureStatus(withoutDetails.runId()));
            assertTrue(reader.lineageForChild(withoutDetails.runId(), child, 0, 1).rows().isEmpty());
            assertTrue(reader.membershipsForPool(withoutDetails.runId(), decision.stage(), decision.pool(), 0, 1)
                    .rows().isEmpty());
        }
    }

    static void assertCleanup(DataSource database) throws SQLException {
        var repository = new JdbcRunRepository(database, TenantProvider.none(), true);
        String stage = "A";
        String pool = "[\"" + "长".repeat(3_000) + "\"]";
        var source = new RunSink.MembershipLine(stage, pool, "source", 42L);
        var edge = new RunSink.LineageLine(stage, "MERGE", "source", "child", 42L);

        var published = RunRecoveryTest.recoveryRecord(RunIds.next(), 1);
        repository.insert(published);
        repository.writeAndPublish(published.runId(), writer -> {
            writer.membership(source);
            writer.lineage(edge);
            return published.published(42, 42, 1, 0, 2);
        });
        assertEquals(List.of(source), repository.membershipsForPool(published.runId(), stage, pool, 0, 1).rows());
        assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.UNCONFIRMED,
                repository.provenanceCaptureStatus(published.runId()));
        assertTrue(repository.membershipsForPool(published.runId(), "a", pool, 0, 1).rows().isEmpty());
        assertTrue(repository.lineageForChild(published.runId(), "Child", 0, 1).rows().isEmpty());

        var failed = RunRecoveryTest.recoveryRecord(RunIds.next(), 2);
        repository.insert(failed);
        assertThrows(IllegalStateException.class, () -> repository.writeAndPublish(failed.runId(), writer -> {
            writer.beginProvenanceCapture();
            for (int i = 0; i < 501; i++) {
                writer.membership(source);
                writer.lineage(edge);
            }
            throw new IllegalStateException("failed before publication");
        }));
        assertEquals(0, storedProvenance(database, failed.runId()));

        var abandoned = RunRecoveryTest.recoveryRecord(RunIds.next(), 1);
        repository.insert(abandoned);
        try (var writer = repository.openEvidence(abandoned.runId())) {
            writer.membership(source);
            writer.lineage(edge);
            writer.commit();
        }
        assertEquals(2, storedProvenance(database, abandoned.runId()));
        assertEquals(ErrorCode.RESULT_NOT_PUBLISHED, assertThrows(AllocationException.class,
                () -> repository.lineageForChild(abandoned.runId(), "child", 0, 1)).code());
        assertEquals(ErrorCode.RESULT_NOT_PUBLISHED, assertThrows(AllocationException.class,
                () -> repository.provenanceCaptureStatus(abandoned.runId())).code());
        assertEquals(1, RunRecovery.abandonAllInterrupted(new JdbcRunRepository(database), 2));
        assertEquals(0, storedProvenance(database, abandoned.runId()));
        assertEquals(List.of(edge), repository.lineageForChild(published.runId(), "child", 0, 1).rows());
    }

    @Test
    void emptyEngineRunHasACompletionMarker(@TempDir Path directory) throws IOException, SQLException {
        var database = SchemaFixture.freshDatabase(directory);
        var repository = new JdbcRunRepository(database, TenantProvider.none(), true);
        Files.writeString(directory.resolve("rule.json"), JdbcServiceTest.RULE);
        Files.writeString(directory.resolve("amounts.csv"), "plant,account,amount\n");
        Files.writeString(directory.resolve("drivers.csv"), "plant,account,weight\nP1,A1,1\n");
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory), directory)) {
            var run = template.submit(RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                    .build());
            var result = template.await(run.runId(), Duration.ofSeconds(10));
            assertEquals(0, result.total());
            assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED,
                    repository.provenanceCaptureStatus(run.runId()));
            assertEquals(1, storedProvenance(database, run.runId()));
            assertTrue(repository.lineageForChild(run.runId(), "child", 0, 1).rows().isEmpty());
        }
    }

    @Test
    void silentlySkippedEvidenceCannotBeMarkedComplete(@TempDir Path directory) throws IOException, SQLException {
        var database = SchemaFixture.freshDatabase(directory);
        var repository = new JdbcRunRepository(database, TenantProvider.none(), true);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER skip_provenance BEFORE INSERT ON allocation_provenance
                    WHEN NEW.parent_row_id = 'skip' BEGIN SELECT RAISE(IGNORE); END
                    """);
        }
        var run = RunRecoveryTest.recoveryRecord(RunIds.next(), 1);
        repository.insert(run);
        var error = assertThrows(AllocationException.class, () -> repository.writeAndPublish(run.runId(), writer -> {
            writer.beginProvenanceCapture();
            writer.lineage(new RunSink.LineageLine("stage", "MERGE", "skip", "child", 1));
            return run.published(1, 1, 0, 0, 2);
        }));
        assertTrue(error.getMessage().contains("stored provenance"));
        assertEquals(RunRepository.Status.RUNNING, repository.find(run.runId()).orElseThrow().status());
        assertEquals(0, storedProvenance(database, run.runId()));
    }

    private static List<List<String>> goldenRows(String name) throws IOException {
        var reader = new CsvReader(Files.readAllBytes(CORPUS.resolve(".golden").resolve(name)));
        reader.read();
        List<List<String>> rows = new ArrayList<>();
        for (List<String> row; (row = reader.read()) != null;) {
            rows.add(row);
        }
        return rows;
    }

    private static int storedProvenance(DataSource database, String runId) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("SELECT COUNT(*) FROM allocation_provenance WHERE run_id = ?")) {
            statement.setString(1, runId);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }
}
