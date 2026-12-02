package io.allocation.conformance;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.service.JdbcRunRepository;
import io.allocation.kernel.service.RunRepository;
import io.allocation.kernel.service.TenantProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the shipped JDBC service using test bytecode that also runs on Java 8. */
class JdbcPublicationTest {

    private static final int ROWS = 19_051;
    private static final int WRITE_BATCH = 4_000;
    private static final Coord COORD = new Coord(new String[]{"ACME", "2026-01", "SKU-A"});

    @Test
    void sqlitePublication(@TempDir Path work) throws Exception {
        SQLiteDataSource source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + work.resolve("allocation.db"));
        assertThrows(IllegalArgumentException.class,
                () -> new JdbcRunRepository(source, TenantProvider.none(), true, 0));
        verify(source, "allocation-sqlite.sql", work);
    }

    @Test
    @EnabledIfSystemProperty(named = "mysql.url", matches = ".+")
    void mysqlPublication(@TempDir Path work) throws Exception {
        String url = System.getProperty("mysql.url");
        String database = schemaName();
        MysqlDataSource admin = mysqlSource(url);
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            try {
                String[] urlParts = url.split("\\?", 2);
                String base = urlParts[0].endsWith("/") ? urlParts[0] : urlParts[0] + "/";
                MysqlDataSource source = mysqlSource(base + database + (urlParts.length == 2 ? "?" + urlParts[1] : ""));
                verify(source, "allocation-mysql8.sql", work);
            } finally {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "postgres.url", matches = ".+")
    void postgresPublication(@TempDir Path work) throws Exception {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(System.getProperty("postgres.url"));
        source.setUser(System.getProperty("postgres.user", "postgres"));
        source.setPassword(System.getProperty("postgres.password", ""));
        source.setReWriteBatchedInserts(true);
        String schema = schemaName();
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                source.setCurrentSchema(schema);
                verify(source, "allocation-postgres.sql", work);
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static MysqlDataSource mysqlSource(String url) throws Exception {
        MysqlDataSource source = new MysqlDataSource();
        source.setURL(url);
        source.setUser(System.getProperty("mysql.user", "root"));
        source.setPassword(System.getProperty("mysql.password", ""));
        source.setRewriteBatchedStatements(true);
        return source;
    }

    private static String schemaName() {
        return "alloc_java8_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static void verify(DataSource source, String ddl, Path work) throws Exception {
        applySchema(source, ddl);
        EmbeddedSkuTest.assertPublishedSkuAfterRestart(source, work, WRITE_BATCH);
        assertBatchPublication(source);
        assertExactProvenanceKeys(source);
        assertFailedBatchCleanup(source);
    }

    private static void assertExactProvenanceKeys(DataSource source) {
        String pool = "[\"sku-é\"]";
        String otherPool = "[\"sku-e\"]";
        RunSink.MembershipLine first = new RunSink.MembershipLine("stage", pool, "source-1", 1);
        RunSink.MembershipLine second = new RunSink.MembershipLine("stage", pool, "source-2", 2);
        RunSink.MembershipLine otherStage = new RunSink.MembershipLine("Stage", pool, "source-3", 3);
        RunSink.MembershipLine otherCoordinate = new RunSink.MembershipLine("Stage", otherPool, "source-4", 4);
        RunSink.MembershipLine revisit = new RunSink.MembershipLine("stage", pool, "source-5", 5);
        RunSink.LineageLine lineage = new RunSink.LineageLine("stage", "MERGE", "source-1", pool, 1);
        RunRepository.RunRecord run = running("native-provenance-keys");
        JdbcRunRepository writer = new JdbcRunRepository(source, TenantProvider.none(), true);
        writer.insert(run);
        writer.writeAndPublish(run.runId(), evidence -> {
            evidence.beginProvenanceCapture();
            evidence.membership(first);
            evidence.lineage(lineage);
            evidence.membership(second);
            evidence.membership(otherStage);
            evidence.membership(otherCoordinate);
            evidence.membership(revisit);
            return run.published(15, 15, 3, 0, 2);
        });
        JdbcRunRepository reader = new JdbcRunRepository(source);
        assertEquals(Arrays.asList(first, second, revisit),
                reader.membershipsForPool(run.runId(), "stage", pool, 0, 10).rows());
        assertEquals(Arrays.asList(otherStage), reader.membershipsForPool(run.runId(), "Stage", pool, 0, 10).rows());
        assertEquals(Arrays.asList(otherCoordinate),
                reader.membershipsForPool(run.runId(), "Stage", otherPool, 0, 10).rows());
        assertEquals(Arrays.asList(lineage), reader.lineageForChild(run.runId(), pool, 0, 10).rows());
    }

    private static void applySchema(DataSource source, String ddl) throws Exception {
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            StringBuilder sql = new StringBuilder();
            for (String line : Files.readAllLines(Paths.get("..", "ddl", ddl), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("--")) {
                    sql.append(line).append('\n');
                    if (trimmed.endsWith(";")) {
                        statement.execute(sql.toString());
                        sql.setLength(0);
                    }
                }
            }
            assertEquals(0, sql.length(), "unterminated schema statement");
        }
    }

    private static void assertBatchPublication(DataSource source) throws Exception {
        JdbcRunRepository writer = new JdbcRunRepository(source, TenantProvider.none(), true, WRITE_BATCH);
        RunRepository.RunRecord run = running("native-batch-publish");
        writer.insert(run);
        writer.writeAndPublish(run.runId(), evidence -> {
            evidence.beginProvenanceCapture();
            writeRows(evidence, 0, ROWS);
            assertEquals(ErrorCode.RESULT_NOT_PUBLISHED, assertThrows(AllocationException.class,
                    () -> writer.provenanceCaptureStatus(run.runId())).code());
            // Run progress also counts intermediate rows. Pagination counts terminal results only.
            return run.published(ROWS, ROWS, 1, ROWS + 16, 2);
        });

        JdbcRunRepository reader = new JdbcRunRepository(source);
        RunRepository.RunRecord published = reader.find(run.runId()).get();
        assertEquals(RunRepository.Status.PUBLISHED, published.status());
        assertEquals(ROWS + 16, published.rowCount());
        assertEquals(ROWS, reader.resultCount(run.runId()));
        assertStoredRows(source, "allocation_result", run.runId(), ROWS);
        assertStoredRows(source, "allocation_result_anchor", run.runId(), (ROWS - 1) / 1_024);
        assertStoredRows(source, "allocation_provenance", run.runId(), ROWS + 1);
        assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED, reader.provenanceCaptureStatus(run.runId()));
        int lastAnchor = (ROWS - 1) / 1_024 * 1_024;
        assertEquals(Arrays.asList(result(lastAnchor - 1), result(lastAnchor), result(lastAnchor + 1)),
                reader.resultsAtOffset(run.runId(), lastAnchor - 1, 3));
        JdbcRunRepository.ProvenancePage<RunSink.MembershipLine> first =
                reader.membershipsForPool(run.runId(), "stage", "pool", 0, 2_048);
        assertEquals(2_048, first.rows().size());
        assertEquals(Long.valueOf(2_048), first.nextSequence());
        JdbcRunRepository.ProvenancePage<RunSink.MembershipLine> tail =
                reader.membershipsForPool(run.runId(), "stage", "pool", ROWS - 3, 10);
        assertEquals(Arrays.asList(membership(ROWS - 3), membership(ROWS - 2), membership(ROWS - 1)), tail.rows());
        assertNull(tail.nextSequence());
    }

    private static void assertFailedBatchCleanup(DataSource source) throws Exception {
        JdbcRunRepository writer = new JdbcRunRepository(source, TenantProvider.none(), true, WRITE_BATCH);
        RunRepository.RunRecord run = running("native-batch-failure");
        writer.insert(run);
        IllegalStateException injected = new IllegalStateException("interrupt after staging");
        assertSame(injected, assertThrows(IllegalStateException.class,
                () -> writer.writeAndPublish(run.runId(), evidence -> {
                    evidence.beginProvenanceCapture();
                    // Each row adds two events. A fresh connection observes the configured commit boundary.
                    int firstBatchRows = WRITE_BATCH / 2;
                    writeRows(evidence, 0, firstBatchRows - 1);
                    assertEquals(0, writer.resultCount(run.runId()));
                    writeRows(evidence, firstBatchRows - 1, firstBatchRows);
                    assertEquals(firstBatchRows, writer.resultCount(run.runId()));
                    writeRows(evidence, firstBatchRows, ROWS);
                    throw injected;
                })));
        assertEquals(RunRepository.Status.RUNNING, writer.find(run.runId()).get().status());
        assertEquals(0, writer.resultCount(run.runId()));
        assertStoredRows(source, "allocation_result_anchor", run.runId(), 0);
        assertStoredRows(source, "allocation_provenance", run.runId(), 0);
    }

    private static void assertStoredRows(DataSource source, String table, String runId, int count) throws Exception {
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE run_id = ?")) {
            statement.setString(1, runId);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(count, result.getInt(1), table);
            }
        }
    }

    private static RunRepository.RunRecord running(String runId) {
        return new RunRepository.RunRecord(runId, "native-batch", "rule", null, null, "request", 2,
                RunRepository.Status.RUNNING, 0, 0, 0, 0, null, null, 1, null);
    }

    private static void writeRows(RunRepository.EvidenceWriter evidence, int from, int to) {
        for (int i = from; i < to; i++) {
            evidence.result(result(i));
            evidence.membership(membership(i));
        }
    }

    private static RunSink.ResultLine result(int index) {
        return new RunSink.ResultLine("stage", "result-" + index, COORD, 1);
    }

    private static RunSink.MembershipLine membership(int index) {
        return new RunSink.MembershipLine("stage", "pool", "source-" + index, 1);
    }
}
