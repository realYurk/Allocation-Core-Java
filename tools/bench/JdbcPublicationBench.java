import com.mysql.cj.jdbc.MysqlDataSource;
import com.sun.management.ThreadMXBean;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.service.JdbcRunRepository;
import io.allocation.kernel.service.RunRepository;
import io.allocation.kernel.service.TenantProvider;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Measures synthetic publication and deep reads through the normal JDBC repository on Java 8.
 * Run against a dedicated test server. Each invocation owns and removes its generated schema.
 */
public final class JdbcPublicationBench {
    private static final int POOL_SIZE = 1_000;
    private static final int PAGE_SIZE = 20;
    private static final String STAGE = "allocation";
    private static final ThreadMXBean ALLOCATION_METER = allocationMeter();

    private static final class Timing {
        final double publishMillis;
        final double tailMillis;
        final double pageMillis;
        final double clientAllocatedMiB;

        Timing(double publishMillis, double tailMillis, double pageMillis, double clientAllocatedMiB) {
            this.publishMillis = publishMillis;
            this.tailMillis = tailMillis;
            this.pageMillis = pageMillis;
            this.clientAllocatedMiB = clientAllocatedMiB;
        }
    }

    private JdbcPublicationBench() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3 || args.length > 5 || (!args[0].equals("mysql") && !args[0].equals("postgres"))) {
            throw new IllegalArgumentException("usage: JdbcPublicationBench <mysql|postgres> <result-rows> <repeats>"
                    + " [both|default|rewrite] [batch-size]");
        }
        int rows = Integer.parseInt(args[1]);
        int repeats = Integer.parseInt(args[2]);
        int batchSize = args.length == 5 ? Integer.parseInt(args[4]) : JdbcRunRepository.DEFAULT_EVIDENCE_BATCH_SIZE;
        if (rows < 2_000 || repeats < 1) {
            throw new IllegalArgumentException("result-rows must be at least 2000 and repeats must be positive");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch-size must be positive");
        }
        String mode = args.length >= 4 ? args[3] : "both";
        String[] modes;
        if (mode.equals("both")) {
            modes = new String[]{"default", "rewrite"};
        } else if (mode.equals("default") || mode.equals("rewrite")) {
            modes = new String[]{mode};
        } else {
            throw new IllegalArgumentException("mode must be both, default or rewrite");
        }

        boolean mysql = args[0].equals("mysql");
        String url = System.getenv("ALLOCATION_BENCH_URL");
        if (url == null || !url.startsWith(mysql ? "jdbc:mysql://" : "jdbc:postgresql://")) {
            throw new IllegalArgumentException("set ALLOCATION_BENCH_URL for " + args[0]);
        }
        String schema = "alloc_bench_" + UUID.randomUUID().toString().replace("-", "");
        DataSource admin = dataSource(mysql, url, null, false);
        String ddl = mysql ? "allocation-mysql8.sql" : "allocation-postgres.sql";
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            DatabaseMetaData database = connection.getMetaData();
            System.out.printf("java=%s database=%s %s driver=%s heap_limit_mib=%.1f rows=%d repeats=%d batch_size=%d%n",
                    System.getProperty("java.version"), database.getDatabaseProductName(),
                    database.getDatabaseProductVersion(), database.getDriverVersion(),
                    Runtime.getRuntime().maxMemory() / (1024.0 * 1024), rows, repeats, batchSize);
            printDurability(statement, mysql);
            String scope = mysql ? "DATABASE " : "SCHEMA ";
            statement.execute("CREATE " + scope + schema);
            try {
                DataSource[] sources = new DataSource[modes.length];
                for (int i = 0; i < modes.length; i++) {
                    sources[i] = dataSource(mysql, url, schema, modes[i].equals("rewrite"));
                }
                applySchema(sources[0], ddl);
                benchmark(sources, modes, rows, repeats, batchSize);
            } finally {
                statement.execute("DROP " + scope + schema + (mysql ? "" : " CASCADE"));
            }
        }
    }

    private static void printDurability(Statement statement, boolean mysql) throws SQLException {
        String query = mysql ? "SELECT @@innodb_flush_log_at_trx_commit, @@sync_binlog, @@log_bin"
                : "SELECT current_setting('fsync'), current_setting('synchronous_commit')";
        try (ResultSet settings = statement.executeQuery(query)) {
            require(settings.next(), "missing database settings");
            if (mysql) {
                System.out.printf("innodb_flush_log_at_trx_commit=%s sync_binlog=%s log_bin=%s%n",
                        settings.getString(1), settings.getString(2), settings.getString(3));
            } else {
                System.out.printf("fsync=%s synchronous_commit=%s%n", settings.getString(1), settings.getString(2));
            }
        }
    }

    private static DataSource dataSource(boolean mysql, String url, String schema, boolean rewrite) throws SQLException {
        String user = System.getenv().getOrDefault("ALLOCATION_BENCH_USER", mysql ? "root" : "postgres");
        String password = System.getenv().getOrDefault("ALLOCATION_BENCH_PASSWORD", "");
        if (mysql) {
            MysqlDataSource source = new MysqlDataSource();
            String[] parts = url.split("\\?", 2);
            String address = parts[0].substring("jdbc:mysql://".length());
            int slash = address.indexOf('/');
            if (address.isEmpty() || (slash >= 0 && slash != address.length() - 1)) {
                throw new IllegalArgumentException("ALLOCATION_BENCH_URL must address a MySQL server without a database");
            }
            String server = slash >= 0 ? parts[0] : parts[0] + "/";
            source.setURL(server + (schema == null ? "" : schema) + (parts.length == 2 ? "?" + parts[1] : ""));
            source.setUser(user);
            source.setPassword(password);
            source.setRewriteBatchedStatements(rewrite);
            return source;
        }
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(user);
        source.setPassword(password);
        source.setCurrentSchema(schema);
        source.setReWriteBatchedInserts(rewrite);
        return source;
    }

    private static void applySchema(DataSource source, String ddl) throws Exception {
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            StringBuilder sql = new StringBuilder();
            for (String line : Files.readAllLines(Paths.get("ddl", ddl), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("--")) {
                    sql.append(line).append('\n');
                    if (trimmed.endsWith(";")) {
                        statement.execute(sql.toString());
                        sql.setLength(0);
                    }
                }
            }
            require(sql.length() == 0, "unterminated schema statement");
        }
    }

    private static void benchmark(DataSource[] sources, String[] modes, int rows, int repeats, int batchSize)
            throws SQLException {
        List<List<Timing>> timings = new ArrayList<>(sources.length);
        for (int mode = 0; mode < sources.length; mode++) {
            timings.add(new ArrayList<>(repeats));
            measure(sources[mode], "warmup-" + mode, 2_051, batchSize);
        }
        for (int sample = 0; sample < repeats; sample++) {
            for (int index = 0; index < sources.length; index++) {
                int mode = sample % 2 == 0 ? index : sources.length - 1 - index;
                Timing measured = measure(sources[mode], modes[mode] + "-" + (sample + 1), rows, batchSize);
                timings.get(mode).add(measured);
                printTimings(modes[mode] + " sample=" + (sample + 1), measured, rows);
            }
        }
        for (int mode = 0; mode < sources.length; mode++) {
            List<Timing> samples = timings.get(mode);
            Timing middle = new Timing(
                    median(samples.stream().mapToDouble(sample -> sample.publishMillis).toArray()),
                    median(samples.stream().mapToDouble(sample -> sample.tailMillis).toArray()),
                    median(samples.stream().mapToDouble(sample -> sample.pageMillis).toArray()),
                    median(samples.stream().mapToDouble(sample -> sample.clientAllocatedMiB).toArray()));
            printTimings(modes[mode] + " median", middle, rows);
        }
    }

    private static void printTimings(String label, Timing timing, int rows) {
        System.out.printf(Locale.ROOT,
                "%s publish_ms=%.3f tail_ms=%.3f deep_page_ms=%.3f results_per_s=%.0f client_alloc_mib=%.3f%n",
                label, timing.publishMillis, timing.tailMillis, timing.pageMillis, rows * 1_000.0 / timing.publishMillis,
                timing.clientAllocatedMiB);
    }

    private static Timing measure(DataSource source, String runId, int rows, int batchSize) throws SQLException {
        JdbcRunRepository repository = batchSize == JdbcRunRepository.DEFAULT_EVIDENCE_BATCH_SIZE
                ? new JdbcRunRepository(source, TenantProvider.none(), true)
                : new JdbcRunRepository(source, TenantProvider.none(), true, batchSize);
        long total = amountThrough(rows);
        int pools = (rows - 1) / POOL_SIZE + 1;
        RunRepository.RunRecord run = new RunRepository.RunRecord(runId, "benchmark", "rule", null, null, "request", 2,
                RunRepository.Status.RUNNING, 0, 0, 0, 0, null, null, 1, null);
        repository.insert(run);
        long[] bodyFinished = new long[1];
        long startingBytes = allocatedBytes();
        long start = System.nanoTime();
        repository.writeAndPublish(runId, writer -> {
            writer.beginProvenanceCapture();
            for (int from = 0; from < rows;) {
                int targets = Math.min(POOL_SIZE, rows - from);
                int end = from + targets;
                long poolAmount = amountThrough(end) - amountThrough(from);
                String pool = new Coord(new String[]{"P" + (from / POOL_SIZE), "2026-01", "ALL"}).key();
                writer.pool(new RunRepository.PoolRecord(STAGE, pool, poolAmount, poolAmount, targets));
                for (int row = from; row < end; row++) {
                    RunSink.ResultLine result = result(row);
                    writer.membership(new RunSink.MembershipLine(STAGE, pool, "source-" + row, result.amount()));
                    writer.line(new RunSink.LedgerLine(STAGE, "basis", pool, result.coord().key(), result.rowId(),
                            poolAmount, poolAmount, result.amount(), poolAmount, result.amount(), row - from + 1));
                    writer.result(result);
                }
                from = end;
            }
            bodyFinished[0] = System.nanoTime();
            return run.published(total, total, pools, rows, 2);
        });
        long finished = System.nanoTime();
        long finishingBytes = allocatedBytes();
        double allocatedMiB = startingBytes < 0 || finishingBytes < startingBytes
                ? Double.NaN : (finishingBytes - startingBytes) / (1024.0 * 1024);

        require(repository.find(runId).get().status() == RunRepository.Status.PUBLISHED, "run not published");
        require(repository.resultCount(runId) == rows, "result metadata count");
        require(repository.provenanceCaptureStatus(runId) == JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED,
                "missing provenance completion");
        double deepPage = measureDeepPage(repository, runId, (int) (9L * rows / 10));
        try (Connection connection = source.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*), SUM(amount) FROM allocation_result WHERE run_id = ?")) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    require(result.next() && result.getLong(1) == rows && result.getLong(2) == total,
                            "stored result count and amount");
                }
            }
            verifyCount(connection, runId, "allocation_pool", pools);
            verifyCount(connection, runId, "allocation_line", rows);
            verifyCount(connection, runId, "allocation_provenance", rows + 1L);
            verifyCount(connection, runId, "allocation_result_anchor", (rows - 1) / 1_024);
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM allocation_run WHERE run_id = ?")) {
                statement.setString(1, runId);
                require(statement.executeUpdate() == 1, "sample run cleanup");
            }
        }
        return new Timing(millis(finished - start), millis(finished - bodyFinished[0]), deepPage, allocatedMiB);
    }

    private static ThreadMXBean allocationMeter() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof ThreadMXBean)) {
            return null;
        }
        ThreadMXBean meter = (ThreadMXBean) bean;
        return meter.isThreadAllocatedMemorySupported() && meter.isThreadAllocatedMemoryEnabled() ? meter : null;
    }

    private static long allocatedBytes() {
        return ALLOCATION_METER == null ? -1 : ALLOCATION_METER.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static double measureDeepPage(JdbcRunRepository repository, String runId, int offset) {
        double[] timings = new double[9];
        for (int sample = -3; sample < timings.length; sample++) {
            long start = System.nanoTime();
            List<RunSink.ResultLine> page = repository.resultsAtOffset(runId, offset, PAGE_SIZE);
            double elapsed = millis(System.nanoTime() - start);
            require(page.size() == PAGE_SIZE, "deep page size");
            for (int index = 0; index < PAGE_SIZE; index++) {
                require(result(offset + index).equals(page.get(index)), "deep page row at " + (offset + index));
            }
            if (sample >= 0) {
                timings[sample] = elapsed;
            }
        }
        return median(timings);
    }

    private static void verifyCount(Connection connection, String runId, String table, long expected) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE run_id = ?")) {
            statement.setString(1, runId);
            try (ResultSet result = statement.executeQuery()) {
                require(result.next() && result.getLong(1) == expected, "stored count in " + table);
            }
        }
    }

    private static long amountThrough(int rows) {
        long remainder = rows % 100;
        return rows / 100L * 5_050 + remainder * (remainder + 1) / 2;
    }

    private static RunSink.ResultLine result(int row) {
        Coord coord = new Coord(new String[]{"P" + (row / POOL_SIZE), "2026-01", "SKU-" + (row % POOL_SIZE)});
        return new RunSink.ResultLine(STAGE, "row-" + row, coord, 1 + row % 100);
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static double median(double[] samples) {
        Arrays.sort(samples);
        int middle = samples.length / 2;
        return samples.length % 2 == 0 ? (samples[middle - 1] + samples[middle]) / 2 : samples[middle];
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
