package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.Engine;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.io.Digests;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Persistence through plain JDBC, against the schema in {@code ddl/}.
 *
 * <p>{@code allocation_run} stores run metadata, {@code allocation_pool} records conservation,
 * {@code allocation_line} records allocation decisions, and {@code allocation_result} stores outputs.
 *
 * <p>The repository enforces these properties:
 *
 * <ul>
 *   <li><b>Idempotency is a constraint, not a cache.</b> Inserting a run with an
 *       {@code idempotency_key} that already exists fails in the database, so two processes racing on
 *       the same key cannot both win. The loser is told {@code ALLOC_005} and re-reads the winner; no
 *       in-process lock is involved and none would help across a cluster.</li>
 *   <li><b>A terminal run cannot be rewritten.</b> {@code update} carries {@code status IN
 *       ('PENDING','RUNNING')} in its WHERE clause, so an accidental second publish updates zero rows
 *       and fails loudly instead of overwriting history.</li>
 *   <li><b>Evidence is written once.</b> Pools, lines and results use the run's own sequence numbers,
 *       so a second write collides on the primary key. A retry that reached this point is a bug in the
 *       caller, and it is better to hear about it than to silently duplicate an audit trail.</li>
 *   <li><b>A run belongs to one tenant.</b> When a {@link TenantProvider} is configured, every path that
 *       turns a caller's run id into a run adds {@code tenant_id = ?}, and a run belonging to another
 *       tenant does not exist as far as that caller is concerned. The evidence tables are not filtered
 *       and do not need to be: {@code run_id} is a global primary key, so they are only reachable
 *       through a run that was already resolved.</li>
 * </ul>
 *
 * <p>The streaming writer commits evidence in batches. Its final transaction publishes the status and
 * the count of stored results with the last batch. The service reads earlier batches only after
 * publication. A bulk import can change the stored evidence and invalidates the count in its transaction.
 *
 * <p>The data source's lifecycle belongs to the host: this class never closes it. In production that is
 * a pool (HikariCP in a Spring Boot application); in a test it is a single connection factory.
 */
public final class JdbcRunRepository implements RunRepository {

    private static final Logger LOG = Logger.getLogger(JdbcRunRepository.class.getName());

    /** Default number of evidence events per JDBC batch. */
    public static final int DEFAULT_EVIDENCE_BATCH_SIZE = 1_000;
    private static final int VERIFY_COUNT_INTERVAL = 16_384;
    private static final String COUNT_RESULT_RANGE =
            "SELECT COUNT(*) FROM allocation_result WHERE run_id = ? AND seq > ? AND seq <= ?";
    private static final String COUNT_PROVENANCE_RANGE =
            "SELECT COUNT(*) FROM allocation_provenance WHERE run_id = ? AND seq > ? AND seq <= ?";
    private static final String COUNT_EVIDENCE_RANGES =
            "SELECT (" + COUNT_RESULT_RANGE + "), (" + COUNT_PROVENANCE_RANGE + ")";

    /** Stored as row offsets, so changing this interval still permits the positional fallback. */
    private static final int RESULT_ANCHOR_INTERVAL = 1_024;

    private static final int MAX_AUDIT_PAGE_SIZE = 5_000;
    private static final String MEMBERSHIP = "M";
    private static final String LINEAGE = "L";

    private static final String INSERT_RUN = "INSERT INTO allocation_run (run_id, tenant_id, rule_code, rule_sha256, rule_json,\n"
            + "                            idempotency_key, request_sha256, scale, status, input_amount,\n"
            + "                            output_amount, pool_count, row_count, engine_version, failure_code,\n"
            + "                            failure_message, started_at, finished_at)\n"
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)\n";

    private static final String SELECT_RUN = "SELECT run_id, rule_code, rule_sha256, rule_json, idempotency_key, request_sha256, scale,\n"
            + "       status, input_amount, output_amount, pool_count, row_count, failure_code,\n"
            + "       failure_message, started_at, finished_at, tenant_id\n"
            + "  FROM allocation_run\n";

    private static final String UPDATE_RUN_TEMPLATE = "UPDATE allocation_run\n"
            + "   SET status = ?, input_amount = ?, output_amount = ?, pool_count = ?, row_count = ?,\n"
            + "       failure_code = ?, failure_message = ?, finished_at = ?%s\n"
            + " WHERE run_id = ? AND status IN ('PENDING', 'RUNNING')\n";

    private static final String UPDATE_RUN = String.format(UPDATE_RUN_TEMPLATE, "");
    private static final String PUBLISH_WITH_RECOUNT = String.format(UPDATE_RUN_TEMPLATE, ",\n"
            + "       result_count = (SELECT COUNT(*) FROM allocation_result WHERE run_id = allocation_run.run_id)");
    private static final String PUBLISH_WITH_COUNT = String.format(UPDATE_RUN_TEMPLATE, ", result_count = ?");

    private static final String INSERT_POOL = "INSERT INTO allocation_pool (run_id, seq, stage_id, pool_key, input_amount, output_amount, target_count)\n"
            + "VALUES (?, ?, ?, ?, ?, ?, ?)\n";

    private static final String SELECT_POOL = "SELECT stage_id, pool_key, input_amount, output_amount, target_count\n"
            + "  FROM allocation_pool\n"
            + " WHERE run_id = ?\n"
            + " ORDER BY stage_id, pool_key\n";

    private static final String INSERT_LINE = "INSERT INTO allocation_line (run_id, seq, stage_id, rule_id, pool_key, target_key, target_row_id,\n"
            + "                             pool_amount, share_amount, weight, denominator, allocated_amount,\n"
            + "                             settlement_order)\n"
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)\n";

    private static final String LEDGER_COLUMNS = "stage_id, rule_id, pool_key, target_key, target_row_id, pool_amount, share_amount,\n"
            + "weight, denominator, allocated_amount, settlement_order";

    private static final String SELECT_LINE_COLUMNS = "SELECT " + LEDGER_COLUMNS
            + "\n FROM allocation_line WHERE run_id = ?\n";

    private static final String SELECT_LINE_BY_TARGET_ROW = "SELECT " + LEDGER_COLUMNS
            + ", seq\n FROM allocation_line WHERE run_id = ? AND ";

    private static final String SELECT_LINE = SELECT_LINE_COLUMNS + " ORDER BY seq\n";

    private static final String SELECT_LINE_BY_TARGET =
            SELECT_LINE_COLUMNS + "   AND target_key IN (%s)\n ORDER BY seq\n";

    private static final String SELECT_LINE_BY_POOL = SELECT_LINE_COLUMNS
            + "   AND stage_id = ? AND rule_id = ? AND pool_key = ?\n ORDER BY seq\n";

    /** Bound on the IN list, well under every driver's parameter limit and small enough to stay cached. */
    private static final int TARGET_KEYS_PER_QUERY = 400;

    private static final String INSERT_RESULT = "INSERT INTO allocation_result (run_id, seq, stage_id, row_id, coordinate, amount)\n"
            + "VALUES (?, ?, ?, ?, ?, ?)\n";

    private static final String INSERT_RESULT_ANCHOR = "INSERT INTO allocation_result_anchor (run_id, row_offset, seq) VALUES (?, ?, ?)\n";

    private static final String INSERT_PROVENANCE = "INSERT INTO allocation_provenance\n"
            + "       (run_id, seq, kind, stage_id, subject_key, subject_sha256, event_code, parent_row_id, amount)\n"
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)\n";

    private static final String SELECT_PROVENANCE = "SELECT seq, stage_id, subject_key, event_code, parent_row_id, amount\n"
            + "  FROM allocation_provenance\n"
            + " WHERE run_id = ? AND kind = ? AND subject_sha256 = ? AND subject_key = ? AND seq > ?\n";

    // Sequence zero is reserved for the publication marker. Audit pages contain positive sequences.
    private static final String INSERT_PROVENANCE_CAPTURE = "INSERT INTO allocation_provenance\n"
            + "       (run_id, seq, kind, stage_id, subject_key, subject_sha256, event_code, parent_row_id, amount)\n"
            + "VALUES (?, 0, 'C', '', '', ?, NULL, '', 0)\n";

    private static final String SELECT_RESULT = "SELECT stage_id, row_id, coordinate, amount, seq\n"
            + "  FROM allocation_result\n"
            + " WHERE run_id = ?\n"
            + "   AND seq > ?\n"
            + " ORDER BY seq\n"
            + " LIMIT ?\n";

    private static final String SELECT_RESULT_AT_OFFSET = "SELECT stage_id, row_id, coordinate, amount, seq\n"
            + "  FROM allocation_result\n"
            + " WHERE run_id = ?\n"
            + " ORDER BY seq\n"
            + " LIMIT ? OFFSET ?\n";

    private static final String SELECT_RESULT_FROM_ANCHOR = "SELECT stage_id, row_id, coordinate, amount, seq\n"
            + "  FROM allocation_result\n"
            + " WHERE run_id = ?\n"
            + "   AND seq >= (\n"
            + "       SELECT anchor.seq\n"
            + "         FROM allocation_result_anchor anchor\n"
            + "         JOIN allocation_run run ON run.run_id = anchor.run_id\n"
            + "        WHERE anchor.run_id = ? AND anchor.row_offset = ?\n"
            + "          AND run.status = 'PUBLISHED' AND run.result_count IS NOT NULL\n"
            + "   )\n"
            + " ORDER BY seq\n"
            + " LIMIT ? OFFSET ?\n";

    private static final String SELECT_RESULT_COUNT = "SELECT COALESCE(\n"
            + "    (SELECT result_count FROM allocation_run WHERE run_id = ? AND status = 'PUBLISHED'),\n"
            + "    (SELECT COUNT(*) FROM allocation_result WHERE run_id = ?)\n"
            + ")\n";

    /** Appended to a run lookup when there is a tenant in context. */
    private static final String TENANT_CLAUSE = " AND tenant_id = ?";

    private final DataSource dataSource;
    private final String engineVersion;
    private final TenantProvider tenants;
    private final boolean retainProvenance;
    private final int evidenceBatchSize;

    public JdbcRunRepository(DataSource dataSource) {
        this(dataSource, Engine.VERSION);
    }

    /**
     * @param engineVersion stamped on every inserted run; a host that shades the engine can say so here
     */
    public JdbcRunRepository(DataSource dataSource, String engineVersion) {
        this(dataSource, engineVersion, TenantProvider.none());
    }

    /** The common host case: a database, and a tenant to scope it to. */
    public JdbcRunRepository(DataSource dataSource, TenantProvider tenants) {
        this(dataSource, Engine.VERSION, tenants);
    }

    /** Creates a repository with optional source and row lineage evidence for new runs. */
    public JdbcRunRepository(DataSource dataSource, TenantProvider tenants, boolean retainProvenance) {
        this(dataSource, Engine.VERSION, tenants, retainProvenance);
    }

    /**
     * @param evidenceBatchSize positive number of combined pool, ledger, result, and provenance events
     *                          buffered by each streaming writer before flushing and committing
     */
    public JdbcRunRepository(DataSource dataSource, TenantProvider tenants, boolean retainProvenance,
                             int evidenceBatchSize) {
        this(dataSource, Engine.VERSION, tenants, retainProvenance, evidenceBatchSize);
    }

    /**
     * @param tenants the caller's tenant, consulted when a run is written and when one is looked up;
     *                {@link TenantProvider#none()} keeps the repository single-tenant
     */
    public JdbcRunRepository(DataSource dataSource, String engineVersion, TenantProvider tenants) {
        this(dataSource, engineVersion, tenants, false);
    }

    private JdbcRunRepository(DataSource dataSource, String engineVersion, TenantProvider tenants,
                              boolean retainProvenance) {
        this(dataSource, engineVersion, tenants, retainProvenance, DEFAULT_EVIDENCE_BATCH_SIZE);
    }

    private JdbcRunRepository(DataSource dataSource, String engineVersion, TenantProvider tenants,
                              boolean retainProvenance, int evidenceBatchSize) {
        if (evidenceBatchSize < 1) {
            throw new IllegalArgumentException("evidenceBatchSize must be positive");
        }
        this.dataSource = dataSource;
        this.engineVersion = engineVersion;
        this.tenants = tenants == null ? TenantProvider.none() : tenants;
        this.retainProvenance = retainProvenance;
        this.evidenceBatchSize = evidenceBatchSize;
    }

    /**
     * The tenant to write, or {@code null} when there is no tenant context.
     *
     * <p>Read once per row moved, on whatever thread the caller is on. The value goes into the row at
     * insert time and is never re-read: a run belongs to the tenant that submitted it, not to whoever
     * happens to query it later.
     */
    private String tenant() {
        String tenant = tenants.currentTenant();
        return tenant == null || tenant.isEmpty() ? null : tenant;
    }

    private String tenantKey() {
        String tenant = tenant();
        return tenant == null ? "" : tenant;
    }

    // ---------------------------------------------------------------- evidence writer

    @Override
    public EvidenceWriter openEvidence(String runId) {
        return openJdbcEvidence(runId, false);
    }

    @Override
    public RunRecord writeAndPublish(String runId, Function<EvidenceWriter, RunRecord> write) {
        RunRecord published = null;
        try (JdbcEvidenceWriter writer = openJdbcEvidence(runId, true)) {
            RunRecord candidate = write.apply(writer);
            candidate.requirePublicationOf(runId);
            published = candidate;
            writer.finish(published);
            return published;
        } catch (RuntimeException failure) {
            if (published != null && publicationWasCommitted(published, failure)) {
                return published;
            }
            throw failure;
        }
    }

    /** Checks the recorded result only after the failed writer has released its connection. */
    private boolean publicationWasCommitted(RunRecord published, RuntimeException failure) {
        try {
            return find(published.runId()).filter(published::equals).isPresent();
        } catch (RuntimeException lookupFailure) {
            if (lookupFailure != failure) {
                failure.addSuppressed(lookupFailure);
            }
            return false;
        }
    }

    private JdbcEvidenceWriter openJdbcEvidence(String runId, boolean publishing) {
        Connection connection = null;
        try {
            connection = dataSource.getConnection();
            boolean preloaded = publishing && requireUnfinished(connection, runId);
            connection.setAutoCommit(false);
            return new JdbcEvidenceWriter(runId, connection, publishing, preloaded);
        } catch (SQLException e) {
            closeQuietly(connection);
            throw translate("open an evidence writer", e);
        } catch (RuntimeException e) {
            closeQuietly(connection);
            throw e;
        }
    }

    /** Checks the run's status and whether its exclusively owned writer starts with existing result rows. */
    private static boolean requireUnfinished(Connection connection, String runId) throws SQLException {
        boolean preloaded;
        try (PreparedStatement statement = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM allocation_result WHERE run_id = ?)\n"
                + "  FROM allocation_run WHERE run_id = ? AND status IN ('PENDING', 'RUNNING')\n")) {
            statement.setString(1, runId);
            statement.setString(2, runId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                            "run " + runId + " is missing or already finished");
                }
                preloaded = row.getBoolean(1);
            }
        }
        // Release the read snapshot before starting evidence writes when the pool defaults to manual commit.
        if (!connection.getAutoCommit()) {
            connection.rollback();
        }
        return preloaded;
    }

    /** Verifies uncertain JDBC batch counts in primary-key ranges while the writer owns the run. */
    private static final class EvidenceCount {
        private final String countSql;
        private PreparedStatement singleCount;
        private long verifiedThrough;
        private long unverifiedRows;
        private boolean uncertain;
        private boolean mismatch;

        EvidenceCount(String countSql) {
            this.countSql = countSql;
        }

        void recordBatch(int[] affected, int expected, long sequence) {
            if (!uncertain && confirmsInserts(affected, expected)) {
                verifiedThrough = sequence;
            } else {
                uncertain = true;
                unverifiedRows += expected;
            }
        }

        boolean needsCheck(boolean checkpoint) {
            return !mismatch && uncertain && (!checkpoint || unverifiedRows >= VERIFY_COUNT_INTERVAL);
        }

        void verify(Connection connection, String runId, long through) throws SQLException {
            if (singleCount == null) {
                singleCount = connection.prepareStatement(countSql);
            }
            bind(singleCount, 1, runId, through);
            try (ResultSet rows = singleCount.executeQuery()) {
                confirm(rows.next() ? rows.getLong(1) : -1, through);
            }
        }

        void bind(PreparedStatement count, int firstParameter, String runId, long through) throws SQLException {
            count.setString(firstParameter, runId);
            count.setLong(firstParameter + 1, verifiedThrough);
            count.setLong(firstParameter + 2, through);
        }

        void confirm(long found, long through) {
            mismatch = found != unverifiedRows;
            if (!mismatch) {
                verifiedThrough = through;
                unverifiedRows = 0;
            }
        }

        private static boolean confirmsInserts(int[] affected, int expected) {
            if (affected.length != expected) {
                return false;
            }
            for (int rows : affected) {
                if (rows != 1) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Writes evidence in batches, committing as it goes.
     *
     * <p>Committing per batch rather than once at the end is deliberate: a single transaction covering
     * ten million rows holds that much undo log and locks that many pages, which is a database incident
     * rather than a run. Partial evidence is safe here because nothing reads it until the run is
     * published, and because {@link #close()} removes it when the run did not finish.
     */
    private final class JdbcEvidenceWriter implements EvidenceWriter {

        private final String runId;
        private final Connection connection;
        private final PreparedStatement poolStatement;
        private final PreparedStatement lineStatement;
        private final PreparedStatement resultStatement;
        private final boolean publishing;
        private final boolean preloaded;
        private PreparedStatement anchors;
        private PreparedStatement provenance;
        private MessageDigest provenanceDigest;
        private String lastMembershipStage;
        private String lastMembershipPool;
        private String lastMembershipHash;
        private PreparedStatement combinedCount;
        private long seq;
        private long provenanceSequence;
        private long resultRows;
        private int pendingResults;
        private int pendingProvenance;
        private int pending;
        private final EvidenceCount resultVerification = new EvidenceCount(COUNT_RESULT_RANGE);
        private boolean captureProvenance;
        private final EvidenceCount provenanceVerification = new EvidenceCount(COUNT_PROVENANCE_RANGE);
        private AllocationException writeFailure;
        private boolean committed;
        private boolean closed;

        JdbcEvidenceWriter(String runId, Connection connection, boolean publishing, boolean preloaded)
                throws SQLException {
            this.runId = runId;
            this.connection = connection;
            this.publishing = publishing;
            this.preloaded = preloaded;
            this.poolStatement = connection.prepareStatement(INSERT_POOL);
            this.lineStatement = connection.prepareStatement(INSERT_LINE);
            this.resultStatement = connection.prepareStatement(INSERT_RESULT);
        }

        @Override
        public void pool(PoolRecord record) {
            try {
                poolStatement.setString(1, runId);
                poolStatement.setLong(2, ++seq);
                poolStatement.setString(3, record.stageId());
                poolStatement.setString(4, record.poolKey());
                poolStatement.setLong(5, record.inputAmount());
                poolStatement.setLong(6, record.outputAmount());
                poolStatement.setInt(7, record.targetCount());
                poolStatement.addBatch();
                count();
            } catch (SQLException e) {
                throw recordWriteFailure("write pool evidence", e);
            }
        }

        @Override
        public void line(RunSink.LedgerLine line) {
            try {
                lineStatement.setString(1, runId);
                lineStatement.setLong(2, ++seq);
                lineStatement.setString(3, line.stage());
                lineStatement.setString(4, line.rule());
                lineStatement.setString(5, line.pool());
                lineStatement.setString(6, line.target());
                lineStatement.setString(7, line.targetRowId());
                lineStatement.setLong(8, line.poolAmount());
                lineStatement.setLong(9, line.shareAmount());
                lineStatement.setLong(10, line.driverWeight());
                lineStatement.setLong(11, line.driverDenominator());
                lineStatement.setLong(12, line.allocatedAmount());
                lineStatement.setInt(13, line.settlementOrder());
                lineStatement.addBatch();
                count();
            } catch (SQLException e) {
                throw recordWriteFailure("write ledger evidence", e);
            }
        }

        @Override
        public void result(RunSink.ResultLine line) {
            try {
                resultStatement.setString(1, runId);
                resultStatement.setLong(2, ++seq);
                resultStatement.setString(3, line.stage());
                resultStatement.setString(4, line.rowId());
                resultStatement.setString(5, line.coord().key());
                resultStatement.setLong(6, line.amount());
                resultStatement.addBatch();
                long offset = resultRows++;
                if (publishing && !preloaded && offset > 0 && offset % RESULT_ANCHOR_INTERVAL == 0) {
                    if (anchors == null) {
                        anchors = connection.prepareStatement(INSERT_RESULT_ANCHOR);
                    }
                    anchors.setString(1, runId);
                    anchors.setLong(2, offset);
                    anchors.setLong(3, seq);
                    anchors.addBatch();
                }
                pendingResults++;
                count();
            } catch (SQLException e) {
                throw recordWriteFailure("write results", e);
            }
        }

        @Override
        public boolean wantsProvenance() {
            return retainProvenance;
        }

        @Override
        public void beginProvenanceCapture() {
            captureProvenance = publishing && wantsProvenance();
        }

        @Override
        public void membership(RunSink.MembershipLine line) {
            writeProvenance(MEMBERSHIP, line.stage(), line.pool(), null, line.upstreamRowId(), line.inputAmount());
        }

        @Override
        public void lineage(RunSink.LineageLine line) {
            writeProvenance(LINEAGE, line.stage(), line.childRowId(), line.event(), line.parentRowId(),
                    line.parentAmount());
        }

        private void writeProvenance(String kind, String stage, String subject, String event, String parentRow,
                                     long amount) {
            if (!wantsProvenance()) {
                return;
            }
            try {
                if (provenance == null) {
                    provenanceDigest = Digests.sha256();
                    provenance = connection.prepareStatement(INSERT_PROVENANCE);
                }
                provenance.setString(1, runId);
                provenance.setLong(2, ++provenanceSequence);
                provenance.setString(3, kind);
                provenance.setString(4, stage);
                provenance.setString(5, subject);
                provenance.setString(6, MEMBERSHIP.equals(kind)
                        ? membershipHash(stage, subject)
                        : provenanceHash(provenanceDigest, null, subject));
                provenance.setString(7, event);
                provenance.setString(8, parentRow);
                provenance.setLong(9, amount);
                provenance.addBatch();
                pendingProvenance++;
                count();
            } catch (SQLException e) {
                throw recordWriteFailure("write source and lineage evidence", e);
            }
        }

        private String membershipHash(String stage, String pool) {
            // Only reuse the last exact stage and pool identity within this writer.
            if (lastMembershipHash == null || !lastMembershipPool.equals(pool)
                    || !Objects.equals(lastMembershipStage, stage)) {
                lastMembershipHash = provenanceHash(provenanceDigest, stage, pool);
                lastMembershipStage = stage;
                lastMembershipPool = pool;
            }
            return lastMembershipHash;
        }

        private AllocationException recordWriteFailure(String operation, SQLException e) {
            if (writeFailure == null) {
                writeFailure = translate(operation, e);
            }
            return writeFailure;
        }

        private void count() throws SQLException {
            if (++pending >= evidenceBatchSize) {
                flush();
            }
        }

        private void flush() throws SQLException {
            writeBatch();
            if (publishing) {
                verifyCounts(true);
            }
            connection.commit();
        }

        private void writeBatch() throws SQLException {
            poolStatement.executeBatch();
            lineStatement.executeBatch();
            int[] inserted = resultStatement.executeBatch();
            if (publishing && !preloaded) {
                resultVerification.recordBatch(inserted, pendingResults, seq);
            }
            if (anchors != null) {
                anchors.executeBatch();
            }
            if (provenance != null) {
                int[] affected = provenance.executeBatch();
                if (publishing) {
                    provenanceVerification.recordBatch(affected, pendingProvenance, provenanceSequence);
                }
            }
            if (!publishing && pendingResults > 0) {
                invalidateResultIndex(connection, runId);
            }
            pendingResults = 0;
            pendingProvenance = 0;
            pending = 0;
        }

        private void verifyCounts(boolean checkpoint) throws SQLException {
            boolean checkResults = !preloaded && resultVerification.needsCheck(checkpoint);
            boolean checkProvenance = captureProvenance && provenanceVerification.needsCheck(checkpoint);
            // At publication include unexpected rows beyond the writer's last allocated sequence.
            long resultEnd = checkpoint ? seq : Long.MAX_VALUE;
            long provenanceEnd = checkpoint ? provenanceSequence : Long.MAX_VALUE;
            if (checkResults && checkProvenance) {
                if (combinedCount == null) {
                    combinedCount = connection.prepareStatement(COUNT_EVIDENCE_RANGES);
                }
                resultVerification.bind(combinedCount, 1, runId, resultEnd);
                provenanceVerification.bind(combinedCount, 4, runId, provenanceEnd);
                try (ResultSet rows = combinedCount.executeQuery()) {
                    boolean found = rows.next();
                    resultVerification.confirm(found ? rows.getLong(1) : -1, resultEnd);
                    provenanceVerification.confirm(found ? rows.getLong(2) : -1, provenanceEnd);
                }
            } else if (checkResults) {
                resultVerification.verify(connection, runId, resultEnd);
            } else if (checkProvenance) {
                provenanceVerification.verify(connection, runId, provenanceEnd);
            }
        }

        @Override
        public void commit() {
            finish(null);
        }

        private void finish(RunRecord published) {
            if (committed) {
                throw new AllocationException(ErrorCode.INTERNAL,
                        "evidence for " + runId + " was committed twice");
            }
            if (writeFailure != null) {
                throw writeFailure;
            }
            try {
                writeBatch();
                if (published != null) {
                    verifyCounts(false);
                    if (!preloaded && !resultVerification.mismatch) {
                        updateRun(connection, published, PUBLISH_WITH_COUNT, resultRows);
                    } else {
                        updateRun(connection, published, PUBLISH_WITH_RECOUNT, null);
                        deleteResultAnchors(connection, runId);
                    }
                    if (captureProvenance) {
                        completeProvenance();
                    }
                }
                connection.commit();
                committed = true;
            } catch (SQLException e) {
                throw translate(published == null ? "commit evidence" : "publish a run", e);
            }
        }

        private void completeProvenance() throws SQLException {
            if (provenanceVerification.mismatch) {
                throw new AllocationException(ErrorCode.INTERNAL,
                        "stored provenance differs from captured evidence for run " + runId);
            }
            try (PreparedStatement marker = connection.prepareStatement(INSERT_PROVENANCE_CAPTURE)) {
                marker.setString(1, runId);
                marker.setString(2, provenanceHash(null, ""));
                if (marker.executeUpdate() != 1) {
                    throw new AllocationException(ErrorCode.INTERNAL,
                            "cannot record provenance completion for run " + runId);
                }
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (!committed) {
                    Connection cleanupConnection = connection;
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackFailure) {
                        // Cleanup must never commit the unfinished transaction after a failed rollback.
                        closeQuietly(connection);
                        cleanupConnection = null;
                    }
                    discardEvidence(runId, cleanupConnection);
                }
            } finally {
                closeQuietly(combinedCount, resultVerification.singleCount, provenanceVerification.singleCount,
                        provenance, anchors, resultStatement, lineStatement, poolStatement, connection);
            }
        }
    }

    /**
     * Removes whatever a failed run wrote.
     *
     * <p>Runs on the writer's own connection when it still works, and on a fresh one otherwise. A failure
     * to discard is logged rather than thrown: it must not replace the error that caused the run to fail.
     */
    private void discardEvidence(String runId, Connection preferred) {
        Connection connection = preferred;
        boolean owned = false;
        try {
            if (connection == null || connection.isClosed()) {
                connection = dataSource.getConnection();
                owned = true;
                connection.setAutoCommit(false);
            }
            deleteUnpublishedEvidence(connection, runId);
            connection.commit();
        } catch (SQLException e) {
            LOG.log(Level.WARNING,
                    "run " + runId + " failed and its partial evidence could not be discarded", e);
        } finally {
            if (owned && connection != null) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                    // Closing a connection we already failed to use adds nothing.
                }
            }
        }
    }

    private static void deleteUnpublishedEvidence(Connection connection, String runId) throws SQLException {
        // A failed commit call can mean the server committed and only its reply was lost.
        String unpublished = " AND NOT EXISTS (SELECT 1 FROM allocation_run WHERE run_id = ? AND status = 'PUBLISHED')";
        for (String table : ImmutableCollections.list("allocation_provenance", "allocation_result_anchor", "allocation_result",
                "allocation_line", "allocation_pool")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE run_id = ?" + unpublished)) {
                statement.setString(1, runId);
                statement.setString(2, runId);
                statement.executeUpdate();
            }
        }
    }

    private static void closeQuietly(AutoCloseable... resources) {
        for (AutoCloseable resource : resources) {
            if (resource == null) {
                continue;
            }
            try {
                resource.close();
            } catch (Exception ignored) {
                // Closing on the failure path; the caller already has the real error.
            }
        }
    }

    // ---------------------------------------------------------------- runs

    @Override
    public Optional<RunRecord> find(String runId) {
        String tenant = tenant();
        String scope = tenant == null ? "" : TENANT_CLAUSE;
        return queryOne(SELECT_RUN + " WHERE run_id = ?" + scope, "run_id", runId, tenant);
    }

    @Override
    public Optional<RunRecord> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null) {
            // A run submitted without a key is never findable by one. Answering empty here rather than
            // issuing "= NULL" keeps the caller's intent explicit.
            return Optional.empty();
        }
        // Always scoped, with the empty tenant standing in for "no context". A key is only unique within
        // a tenant, so an unscoped lookup would let a batch job collide with a company's key — and, worse,
        // hand it that company's run. Reads of a run id are a different question, answered by find().
        return queryOne(SELECT_RUN + " WHERE idempotency_key = ?" + TENANT_CLAUSE, "idempotency_key", idempotencyKey,
                tenantKey());
    }

    /**
     * Runs in a given state, oldest first.
     *
     * <p>Deliberately <em>not</em> tenant-filtered. This is an operator's query, not a caller's: the
     * startup sweep asks "which runs did a dead process leave behind", and the honest answer is every
     * tenant's. A host that wants a per-tenant view of unfinished work has the columns for it.
     *
     * <p>Ordered by {@code started_at} so a caller that is looking for abandoned runs walks them in the
     * order they died, and limited so a database with a year of unfinished rows does not produce a list
     * the caller cannot use. {@code idx_run_status} covers it.
     */
    @Override
    public List<RunRecord> byStatus(Status status, int limit) {
        String sql = SELECT_RUN + " WHERE status = ? ORDER BY started_at ASC LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, status.name());
            statement.setInt(2, limit);
            try (ResultSet rs = statement.executeQuery()) {
                List<RunRecord> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(run(rs));
                }
                return out;
            }
        } catch (SQLException e) {
            throw translate("read runs by status", e);
        }
    }

    private Optional<RunRecord> queryOne(String sql, String identityColumn, String identity, String expectedTenant) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, identity);
            if (expectedTenant != null) {
                statement.setString(2, expectedTenant);
            }
            try (ResultSet rs = statement.executeQuery()) {
                // Legacy databases may match other spellings under a case-insensitive collation.
                if (!rs.next() || !Objects.equals(identity, rs.getString(identityColumn))
                        || (expectedTenant != null && !expectedTenant.equals(rs.getString("tenant_id")))) {
                    return Optional.empty();
                }
                return Optional.of(run(rs));
            }
        } catch (SQLException e) {
            throw translate("read a run", e);
        }
    }

    @Override
    public void insert(RunRecord run) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(INSERT_RUN)) {
            statement.setString(1, run.runId());
            // '' rather than NULL, so the column is never ambiguous and the composite unique key behaves
            // the same whether or not the host has tenants.
            statement.setString(2, tenantKey());
            statement.setString(3, run.ruleCode());
            statement.setString(4, run.ruleSha256());
            statement.setString(5, run.ruleJson());
            statement.setString(6, run.idempotencyKey());
            statement.setString(7, run.requestSha256());
            statement.setInt(8, run.precision());
            statement.setString(9, run.status().name());
            statement.setLong(10, run.inputAmount());
            statement.setLong(11, run.outputAmount());
            statement.setInt(12, run.poolCount());
            statement.setLong(13, run.rowCount());
            statement.setString(14, engineVersion);
            statement.setString(15, run.failureCode());
            statement.setString(16, run.failureMessage());
            statement.setLong(17, run.startedAtEpochMs());
            if (run.finishedAtEpochMs() == null) {
                statement.setNull(18, java.sql.Types.BIGINT);
            } else {
                statement.setLong(18, run.finishedAtEpochMs());
            }
            statement.executeUpdate();
        } catch (SQLException e) {
            if (isUniqueViolation(e)) {
                throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        "run " + run.runId() + " or its idempotency key already exists", e);
            }
            throw translate("insert a run", e);
        }
    }

    /**
     * Applies a terminal status.
     *
     * <p>Not tenant-filtered, and it does not need to be: the only caller is the worker that was handed
     * the record at submit time, on a thread that has no tenant context of its own. The guard that
     * matters here is the status one.
     */
    @Override
    public void update(RunRecord run) {
        inTransaction("update a run", connection -> {
            updateRun(connection, run, UPDATE_RUN, null);
            if (run.isAbandoned()) {
                deleteUnpublishedEvidence(connection, run.runId());
            }
        });
    }

    private static void updateRun(Connection connection, RunRecord run, String sql, Long resultCount)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, run.status().name());
            statement.setLong(2, run.inputAmount());
            statement.setLong(3, run.outputAmount());
            statement.setInt(4, run.poolCount());
            statement.setLong(5, run.rowCount());
            statement.setString(6, run.failureCode());
            statement.setString(7, run.failureMessage());
            if (run.finishedAtEpochMs() == null) {
                statement.setNull(8, java.sql.Types.BIGINT);
            } else {
                statement.setLong(8, run.finishedAtEpochMs());
            }
            int runParameter = 9;
            if (resultCount != null) {
                statement.setLong(runParameter++, resultCount);
            }
            statement.setString(runParameter, run.runId());
            if (statement.executeUpdate() == 0) {
                throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        "run " + run.runId() + " is missing or already finished; " + run.status() + " was not applied");
            }
        }
    }

    // ---------------------------------------------------------------- evidence

    @Override
    public void savePools(String runId, List<PoolRecord> pools) {
        if (pools.isEmpty()) {
            return;
        }
        inTransaction("save pool evidence", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_POOL)) {
                int pending = 0;
                long seq = 0L;
                for (PoolRecord pool : pools) {
                    statement.setString(1, runId);
                    statement.setLong(2, ++seq);
                    statement.setString(3, pool.stageId());
                    statement.setString(4, pool.poolKey());
                    statement.setLong(5, pool.inputAmount());
                    statement.setLong(6, pool.outputAmount());
                    statement.setInt(7, pool.targetCount());
                    statement.addBatch();
                    if (++pending == DEFAULT_EVIDENCE_BATCH_SIZE) {
                        statement.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    statement.executeBatch();
                }
            }
        });
    }

    @Override
    public void saveLines(String runId, List<RunSink.LedgerLine> lines) {
        if (lines.isEmpty()) {
            return;
        }
        inTransaction("save ledger evidence", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_LINE)) {
                int pending = 0;
                long seq = 0L;
                for (RunSink.LedgerLine line : lines) {
                    statement.setString(1, runId);
                    statement.setLong(2, ++seq);
                    statement.setString(3, line.stage());
                    statement.setString(4, line.rule());
                    statement.setString(5, line.pool());
                    statement.setString(6, line.target());
                    statement.setString(7, line.targetRowId());
                    statement.setLong(8, line.poolAmount());
                    statement.setLong(9, line.shareAmount());
                    statement.setLong(10, line.driverWeight());
                    statement.setLong(11, line.driverDenominator());
                    statement.setLong(12, line.allocatedAmount());
                    statement.setInt(13, line.settlementOrder());
                    statement.addBatch();
                    if (++pending == DEFAULT_EVIDENCE_BATCH_SIZE) {
                        statement.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    statement.executeBatch();
                }
            }
        });
    }

    @Override
    public void saveResults(String runId, List<RunSink.ResultLine> results) {
        if (results.isEmpty()) {
            return;
        }
        inTransaction("save results", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_RESULT)) {
                int pending = 0;
                long seq = 0L;
                for (RunSink.ResultLine line : results) {
                    statement.setString(1, runId);
                    statement.setLong(2, ++seq);
                    statement.setString(3, line.stage());
                    statement.setString(4, line.rowId());
                    // The coordinate is stored as the engine's own canonical key, so a value read back
                    // is byte-identical to a value computed now. One column instead of up to thirty.
                    statement.setString(5, line.coord().key());
                    statement.setLong(6, line.amount());
                    statement.addBatch();
                    if (++pending == DEFAULT_EVIDENCE_BATCH_SIZE) {
                        statement.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    statement.executeBatch();
                }
            }
            invalidateResultIndex(connection, runId);
        });
    }

    private static void invalidateResultIndex(Connection connection, String runId) throws SQLException {
        // A low-level import can fill sequence gaps before a previously indexed position.
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE allocation_run SET result_count = NULL WHERE run_id = ? AND result_count IS NOT NULL")) {
            update.setString(1, runId);
            if (update.executeUpdate() == 0) {
                return;
            }
        }
        deleteResultAnchors(connection, runId);
    }

    private static void deleteResultAnchors(Connection connection, String runId) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM allocation_result_anchor WHERE run_id = ?")) {
            delete.setString(1, runId);
            delete.executeUpdate();
        }
    }

    @Override
    public List<PoolRecord> pools(String runId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_POOL)) {
            statement.setString(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                List<PoolRecord> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new PoolRecord(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                            rs.getInt(5)));
                }
                return out;
            }
        } catch (SQLException e) {
            throw translate("read pool evidence", e);
        }
    }

    @Override
    public List<RunSink.LedgerLine> lines(String runId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_LINE)) {
            statement.setString(1, runId);
            List<RunSink.LedgerLine> out = new ArrayList<>();
            readLines(statement, out);
            return out;
        } catch (SQLException e) {
            throw translate("read ledger evidence", e);
        }
    }

    /**
     * Reads only the ledger lines of the given coordinates.
     *
     * <p>Chunked rather than one statement with a thousand placeholders: the IN list of a 500-row page is
     * 500 parameters, which is legal on MySQL and PostgreSQL but starts to defeat statement caching, and
     * the chunk size is a number this class can defend.
     */
    @Override
    public List<RunSink.LedgerLine> linesForTargets(String runId, Collection<String> targetKeys) {
        if (targetKeys == null || targetKeys.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> keys = new ArrayList<>(new LinkedHashSet<>(targetKeys));
        List<RunSink.LedgerLine> out = new ArrayList<>();
        try (Connection connection = dataSource.getConnection()) {
            for (int start = 0; start < keys.size(); start += TARGET_KEYS_PER_QUERY) {
                List<String> chunk = keys.subList(start, Math.min(keys.size(), start + TARGET_KEYS_PER_QUERY));
                String sql = String.format(SELECT_LINE_BY_TARGET, String.join(",", Collections.nCopies(chunk.size(), "?")));
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, runId);
                    for (int i = 0; i < chunk.size(); i++) {
                        statement.setString(2 + i, chunk.get(i));
                    }
                    readLines(statement, out);
                }
            }
            return out;
        } catch (SQLException e) {
            throw translate("read ledger evidence for targets", e);
        }
    }

    @Override
    public List<RunSink.LedgerLine> linesForPool(String runId, String stageId, String ruleId, String poolKey) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_LINE_BY_POOL)) {
            statement.setString(1, runId);
            statement.setString(2, stageId);
            statement.setString(3, ruleId);
            statement.setString(4, poolKey);
            List<RunSink.LedgerLine> out = new ArrayList<>();
            readLines(statement, out);
            return out;
        } catch (SQLException e) {
            throw translate("read ledger evidence for a pool", e);
        }
    }

    /** Whether a published run has a persisted provenance completion marker. */
    public enum ProvenanceCaptureStatus {
        CAPTURED,
        UNCONFIRMED
    }

    /** Reads capture status independently of whether a pool or child-row query matches any evidence. */
    public ProvenanceCaptureStatus provenanceCaptureStatus(String runId) {
        requirePublishedAuditRun(runId);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM allocation_provenance WHERE run_id = ? AND seq = 0 AND kind = 'C'")) {
            statement.setString(1, runId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? ProvenanceCaptureStatus.CAPTURED : ProvenanceCaptureStatus.UNCONFIRMED;
            }
        } catch (SQLException e) {
            throw translate("read provenance capture status", e);
        }
    }

    /** One ordered page of audit rows. Pass zero initially and use the next sequence for later pages. */
    public static final class ProvenancePage<T> {
        private final List<T> rows;
        private final Long nextSequence;

        public ProvenancePage(List<T> rows, Long nextSequence) {
            rows = ImmutableCollections.listCopy(rows);
            this.rows = rows;
            this.nextSequence = nextSequence;
        }

        public List<T> rows() {
            return rows;
        }

        public Long nextSequence() {
            return nextSequence;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ProvenancePage<?> other = (ProvenancePage<?>) object;
            return Objects.equals(rows, other.rows)
                    && Objects.equals(nextSequence, other.nextSequence);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(rows);
            hash = 31 * hash + Objects.hashCode(nextSequence);
            return hash;
        }

        @Override
        public String toString() {
            return "ProvenancePage[rows=" + rows
                    + ", nextSequence=" + nextSequence + ']';
        }

    }

    /** Source rows that entered a pool in the given stage of a published run. */
    public ProvenancePage<RunSink.MembershipLine> membershipsForPool(
            String runId, String stageId, String poolKey, long afterSequence, int limit) {
        return provenancePage(runId, MEMBERSHIP, Objects.requireNonNull(stageId), poolKey, afterSequence, limit,
                row -> new RunSink.MembershipLine(row.getString(2), row.getString(3), row.getString(5), row.getLong(6)));
    }

    /** Recorded lineage edges that enter a child row in a published run. */
    public ProvenancePage<RunSink.LineageLine> lineageForChild(
            String runId, String childRowId, long afterSequence, int limit) {
        return provenancePage(runId, LINEAGE, null, childRowId, afterSequence, limit,
                row -> new RunSink.LineageLine(row.getString(2), row.getString(4), row.getString(5),
                        row.getString(3), row.getLong(6)));
    }

    /** Decisions for the exact target row ID in a published run, ordered by ledger sequence. */
    public ProvenancePage<RunSink.LedgerLine> ledgerForTargetRow(
            String runId, String targetRowId, long afterSequence, int limit) {
        Objects.requireNonNull(targetRowId);
        validateAuditPage(afterSequence, limit);
        requirePublishedAuditRun(runId);
        try (Connection connection = dataSource.getConnection()) {
            String database = connection.getMetaData().getDatabaseProductName();
            String targetRowEquals = "SQLite".equals(database)
                    ? "target_row_id COLLATE BINARY = ?" : "target_row_id = ?";
            // Keep the indexed equality and apply any additional exact comparison before LIMIT.
            String exact;
            switch (database) {
                case "MySQL":
                    exact = " AND CAST(target_row_id AS BINARY) = CAST(? AS BINARY)";
                    break;
                case "PostgreSQL":
                    exact = " AND target_row_id COLLATE \"C\" = ?";
                    break;
                default:
                    exact = "";
                    break;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT_LINE_BY_TARGET_ROW + targetRowEquals + " AND seq > ?" + exact + " ORDER BY seq LIMIT ?")) {
                statement.setString(1, runId);
                statement.setString(2, targetRowId);
                statement.setLong(3, afterSequence);
                int limitParameter = 4;
                if (!exact.isEmpty()) {
                    statement.setString(limitParameter++, targetRowId);
                }
                statement.setInt(limitParameter, limit + 1);
                return readAuditPage(statement, 12, limit, JdbcRunRepository::readLedgerLine);
            }
        } catch (SQLException e) {
            throw translate("read ledger by target row", e);
        }
    }

    @FunctionalInterface
    private interface AuditRowReader<T> {
        T read(ResultSet row) throws SQLException;
    }

    private <T> ProvenancePage<T> provenancePage(String runId, String kind, String stage, String subject,
                                                 long afterSequence, int limit, AuditRowReader<T> read) {
        validateAuditPage(afterSequence, limit);
        requirePublishedAuditRun(runId);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_PROVENANCE + " ORDER BY seq LIMIT ?")) {
            statement.setString(1, runId);
            statement.setString(2, kind);
            statement.setString(3, provenanceHash(stage, subject));
            statement.setString(4, subject);
            statement.setLong(5, afterSequence);
            statement.setInt(6, limit + 1);
            return readAuditPage(statement, 1, limit, row -> {
                if (!subject.equals(row.getString(3)) || (stage != null && !stage.equals(row.getString(2)))) {
                    throw new AllocationException(ErrorCode.INTERNAL, "provenance subject mismatch for run " + runId);
                }
                return read.read(row);
            });
        } catch (SQLException e) {
            throw translate("read source and lineage evidence", e);
        }
    }

    private static <T> ProvenancePage<T> readAuditPage(PreparedStatement statement, int sequenceColumn, int limit,
                                                       AuditRowReader<T> read) throws SQLException {
        try (ResultSet row = statement.executeQuery()) {
            List<T> rows = new ArrayList<>();
            long sequence = 0;
            while (row.next()) {
                if (rows.size() == limit) {
                    return new ProvenancePage<>(rows, sequence);
                }
                rows.add(read.read(row));
                sequence = row.getLong(sequenceColumn);
            }
            return new ProvenancePage<>(rows, null);
        }
    }

    private static void validateAuditPage(long afterSequence, int limit) {
        if (afterSequence < 0 || limit < 1 || limit > MAX_AUDIT_PAGE_SIZE) {
            throw new AllocationException(ErrorCode.RULE_INVALID,
                    "audit cursor must be nonnegative and limit must be 1.." + MAX_AUDIT_PAGE_SIZE);
        }
    }

    private void requirePublishedAuditRun(String runId) {
        RunRecord run = find(runId).orElseThrow(() ->
                new AllocationException(ErrorCode.RUN_NOT_FOUND, "run not found: " + runId));
        if (run.status() != Status.PUBLISHED) {
            throw new AllocationException(ErrorCode.RESULT_NOT_PUBLISHED, "run is not published: " + runId);
        }
    }

    private static String provenanceHash(String stage, String subject) {
        return provenanceHash(Digests.sha256(), stage, subject);
    }

    private static String provenanceHash(MessageDigest digest, String stage, String subject) {
        Objects.requireNonNull(subject);
        // A length prefix keeps stage/pool identity unambiguous. The full value is stored separately.
        String identity = stage == null ? subject : stage.length() + ":" + stage + subject;
        return Digests.hex(digest.digest(identity.getBytes(StandardCharsets.UTF_8)));
    }

    private static void readLines(PreparedStatement statement, List<RunSink.LedgerLine> into) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                into.add(readLedgerLine(rs));
            }
        }
    }

    private static RunSink.LedgerLine readLedgerLine(ResultSet row) throws SQLException {
        return new RunSink.LedgerLine(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5), row.getLong(6), row.getLong(7), row.getLong(8),
                row.getLong(9), row.getLong(10), row.getInt(11));
    }

    @Override
    public List<RunSink.ResultLine> results(String runId, long afterSeq, int limit) {
        return readResults(runId, afterSeq, limit, false).rows();
    }

    @Override
    public List<RunSink.ResultLine> resultsAtOffset(String runId, long offset, int limit) {
        if (offset >= RESULT_ANCHOR_INTERVAL && limit > 0) {
            List<RunSink.ResultLine> indexed = readIndexedResults(runId, offset, limit);
            if (!indexed.isEmpty()) {
                return indexed;
            }
        }
        return readResults(runId, offset, limit, true).rows();
    }

    private List<RunSink.ResultLine> readIndexedResults(String runId, long offset, int limit) {
        int remainder = (int) (offset % RESULT_ANCHOR_INTERVAL);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_RESULT_FROM_ANCHOR)) {
            statement.setString(1, runId);
            statement.setString(2, runId);
            statement.setLong(3, offset - remainder);
            statement.setInt(4, limit);
            statement.setInt(5, remainder);
            return readResultPage(statement).rows();
        } catch (SQLException e) {
            throw translate("read indexed results", e);
        }
    }

    @Override
    public void scanResults(String runId, int batchSize, java.util.function.Consumer<RunSink.ResultLine> consumer) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        long afterSeq = 0;
        while (true) {
            ResultPage page = readResults(runId, afterSeq, batchSize, false);
            page.rows().forEach(consumer);
            if (page.rows().size() < batchSize) {
                return;
            }
            afterSeq = page.lastSeq();
        }
    }

    private static final class ResultPage {
        private final List<RunSink.ResultLine> rows;
        private final long lastSeq;

        private ResultPage(List<RunSink.ResultLine> rows, long lastSeq) {
            this.rows = rows;
            this.lastSeq = lastSeq;
        }

        public List<RunSink.ResultLine> rows() {
            return rows;
        }

        public long lastSeq() {
            return lastSeq;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ResultPage other = (ResultPage) object;
            return Objects.equals(rows, other.rows)
                    && lastSeq == other.lastSeq;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(rows);
            hash = 31 * hash + Long.hashCode(lastSeq);
            return hash;
        }

        @Override
        public String toString() {
            return "ResultPage[rows=" + rows
                    + ", lastSeq=" + lastSeq + ']';
        }

    }

    private ResultPage readResults(String runId, long position, int limit, boolean byOffset) {
        if (limit <= 0) {
            return new ResultPage(Collections.emptyList(), 0);
        }
        String sql = byOffset ? SELECT_RESULT_AT_OFFSET : SELECT_RESULT;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setLong(byOffset ? 3 : 2, Math.max(0L, position));
            statement.setInt(byOffset ? 2 : 3, limit);
            return readResultPage(statement);
        } catch (SQLException e) {
            throw translate("read results", e);
        }
    }

    private static ResultPage readResultPage(PreparedStatement statement) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            List<RunSink.ResultLine> out = new ArrayList<>();
            long lastSeq = 0;
            while (rs.next()) {
                out.add(new RunSink.ResultLine(rs.getString(1), rs.getString(2),
                        coordinate(rs.getString(3)), rs.getLong(4)));
                lastSeq = rs.getLong(5);
            }
            return new ResultPage(out, lastSeq);
        }
    }

    /**
     * Parses a stored coordinate key.
     *
     * <p>Corruption here means someone edited the table by hand, which is exactly the kind of fault that
     * must surface as a named error rather than as a bare {@code IllegalArgumentException} in a stack
     * trace nobody reads.
     */
    private static Coord coordinate(String key) {
        try {
            return Coord.parse(key);
        } catch (RuntimeException e) {
            throw new AllocationException(ErrorCode.INTERNAL, "stored coordinate is corrupt: " + key, e);
        }
    }

    @Override
    public int resultCount(String runId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_RESULT_COUNT)) {
            statement.setString(1, runId);
            statement.setString(2, runId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw translate("count results", e);
        }
    }

    // ---------------------------------------------------------------- plumbing

    /** One unit of work; the caller's lambda runs inside a transaction that is rolled back on failure. */
    @FunctionalInterface
    private interface Work {
        void run(Connection connection) throws SQLException;
    }

    private void inTransaction(String what, Work work) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException e) {
            if (isUniqueViolation(e)) {
                throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        what + " was already recorded for this run", e);
            }
            throw translate(what, e);
        }
    }

    private static RunRecord run(ResultSet rs) throws SQLException {
        long finished = rs.getLong("finished_at");
        Long finishedAt = rs.wasNull() ? null : finished;
        return new RunRecord(rs.getString("run_id"), rs.getString("rule_code"), rs.getString("rule_sha256"),
                rs.getString("rule_json"), rs.getString("idempotency_key"), rs.getString("request_sha256"),
                rs.getInt("scale"), Status.valueOf(rs.getString("status")), rs.getLong("input_amount"),
                rs.getLong("output_amount"), rs.getInt("pool_count"), rs.getLong("row_count"),
                rs.getString("failure_code"), rs.getString("failure_message"), rs.getLong("started_at"),
                finishedAt);
    }

    /**
     * Recognises a uniqueness violation across the three supported databases.
     *
     * <p>There is no portable signal for this: SQLite reports SQLState 23000 with message "UNIQUE
     * constraint failed", PostgreSQL reports 23505, MySQL reports vendor code 1062. Matching on all
     * three is uglier than a single check and considerably better than treating a lost idempotency race
     * as an internal error.
     */
    private static boolean isUniqueViolation(SQLException e) {
        String state = e.getSQLState();
        // PostgreSQL is precise: 23505 is unique_violation, and 23503 (foreign key) must not be
        // mistaken for it. MySQL uses 23000 for both duplicate key and foreign key, so the vendor code
        // is the only discriminator. SQLite reports 23000 with a message.
        if ("23505".equals(state) || e.getErrorCode() == 1_062) {
            return true;
        }
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("unique") || lower.contains("duplicate");
    }

    private static AllocationException translate(String what, SQLException e) {
        return new AllocationException(ErrorCode.INTERNAL, "cannot " + what + ": " + e.getMessage(), e);
    }
}
