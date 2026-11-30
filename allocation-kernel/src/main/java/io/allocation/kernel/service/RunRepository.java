package io.allocation.kernel.service;

import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.exec.RunSink;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Persistence port for runs and their evidence.
 *
 * <p>Deliberately narrow: the kernel does not know whether the rows live in MySQL, in a file, or in a
 * map. What it does insist on is that a run is created before it executes and updated exactly once to a
 * terminal status, so a crashed process leaves a visibly unfinished run instead of a missing one.
 *
 * <p>Idempotency is a unique key on {@code idempotencyKey}, not a cache. Two concurrent submissions
 * with the same key must resolve to one run; the second one loses the insert and reads the winner.
 */
public interface RunRepository {

    /** Lifecycle states. Only the terminal ones may never change again. */
    enum Status {
        PENDING,
        RUNNING,
        PUBLISHED,
        FAILED,
        CANCELLED;

        public boolean terminal() {
            return this == PUBLISHED || this == FAILED || this == CANCELLED;
        }
    }

    /**
     * One run.
     *
     * @param requestSha256 digest of rule plus input, used to detect an idempotency conflict
     * @param precision     decimal places the amounts in this run are scaled to; an amount without it
     *                      is an integer of unknown magnitude, so it is stored with the run rather than
     *                      re-derived from whatever rule happens to be current when someone reads it
     * @param ruleJson      the rule document this run executed, byte for byte. {@code ruleSha256} alone
     *                      was decoration: it recorded which document was executed but not what it said,
     *                      so every read path re-read *today's* document by code and used its precision
     *                      and dimension order to label yesterday's integers. Storing the bytes makes a
     *                      run able to prove its own rule, and makes the digest checkable instead of
     *                      merely recorded. {@code null} on rows written before this column existed.
     */
    record RunRecord(String runId, String ruleCode, String ruleSha256, String ruleJson, String idempotencyKey,
                     String requestSha256, int precision, Status status, long inputAmount, long outputAmount,
                     int poolCount, long rowCount, String failureCode, String failureMessage,
                     long startedAtEpochMs, Long finishedAtEpochMs) {

        public RunRecord withStatus(Status next) {
            return new RunRecord(runId, ruleCode, ruleSha256, ruleJson, idempotencyKey, requestSha256, precision,
                    next, inputAmount, outputAmount, poolCount, rowCount, failureCode, failureMessage,
                    startedAtEpochMs, finishedAtEpochMs);
        }

        public RunRecord published(long input, long output, int pools, long rows, long finishedAt) {
            return new RunRecord(runId, ruleCode, ruleSha256, ruleJson, idempotencyKey, requestSha256, precision,
                    Status.PUBLISHED, input, output, pools, rows, null, null, startedAtEpochMs, finishedAt);
        }

        public RunRecord failed(String code, String message, long finishedAt) {
            return new RunRecord(runId, ruleCode, ruleSha256, ruleJson, idempotencyKey, requestSha256, precision,
                    Status.FAILED, inputAmount, outputAmount, poolCount, rowCount, code, message,
                    startedAtEpochMs, finishedAt);
        }

        boolean isAbandoned() {
            return status == Status.FAILED && ErrorCode.ABANDONED.code().equals(failureCode);
        }

        /**
         * The run was stopped by its caller.
         *
         * <p>Distinct from {@code FAILED}: nothing went wrong, somebody changed their mind, and the
         * distinction is what keeps an operator dashboard from showing a cancellation as an incident.
         * The failure fields are cleared, since a cancellation has no error to report.
         */
        public RunRecord cancelled(long finishedAt) {
            return new RunRecord(runId, ruleCode, ruleSha256, ruleJson, idempotencyKey, requestSha256, precision,
                    Status.CANCELLED, inputAmount, outputAmount, poolCount, rowCount, null, null,
                    startedAtEpochMs, finishedAt);
        }

        void requirePublicationOf(String expectedRunId) {
            if (status != Status.PUBLISHED || !runId.equals(expectedRunId)) {
                throw new IllegalArgumentException("expected a PUBLISHED record for run " + expectedRunId);
            }
        }
    }

    /** One pool's balance evidence. */
    record PoolRecord(String stageId, String poolKey, long inputAmount, long outputAmount, int targetCount) {
    }

    /**
     * Streaming writer for one run's evidence.
     *
     * <p>Exists because a run cannot be required to hold its results in memory until the end: at a
     * million rows that is hundreds of megabytes, and at ten million it does not fit at all. A writer is
     * obtained before execution, fed as rows are produced, and committed once.
     *
     * <p>Two guarantees make this safe to read while a run is in flight:
     *
     * <ul>
     *   <li>The service never reports a run as {@code PUBLISHED} before {@link EvidenceWriter#commit()},
     *       so a reader that respects the status can never observe half a result set.</li>
     *   <li>Closing without committing discards everything written, so a failed run leaves no rows
     *       behind to be mistaken for an answer.</li>
     * </ul>
     */
    interface EvidenceWriter extends AutoCloseable {

        void pool(PoolRecord record);

        void line(RunSink.LedgerLine line);

        void result(RunSink.ResultLine line);

        /** Whether this writer retains source-to-pool and row lineage evidence. */
        default boolean wantsProvenance() {
            return false;
        }

        /** Called before execution starts with provenance retention, including empty runs. */
        default void beginProvenanceCapture() {
        }

        default void membership(RunSink.MembershipLine line) {
        }

        default void lineage(RunSink.LineageLine line) {
        }

        /** Makes everything written so far durable. Call exactly once, before the run is published. */
        void commit();

        /** Releases resources; discards the evidence when {@link #commit()} was never called. */
        @Override
        void close();
    }

    /** Opens a writer for a run that is about to execute. */
    EvidenceWriter openEvidence(String runId);

    /**
     * Writes an unfinished run's evidence and publishes the returned terminal record. The caller
     * owns the run exclusively. The callback leaves committing and closing to this method.
     * A repository can override this method to commit its evidence and status together. The default
     * releases the writer before requesting the status update.
     */
    default RunRecord writeAndPublish(String runId, Function<EvidenceWriter, RunRecord> write) {
        RunRecord published;
        try (EvidenceWriter writer = openEvidence(runId)) {
            published = write.apply(writer);
            published.requirePublicationOf(runId);
            writer.commit();
        }
        update(published);
        return published;
    }

    /**
     * The run, if this caller may see it.
     *
     * <p>An implementation that is scoped by {@link TenantProvider} returns empty for a run of another
     * tenant, exactly as for an id that never existed. A host writing its own repository — a MyBatis
     * mapper, say — must do the same, and must do it here rather than in its controllers: this is the
     * only method through which the engine reaches a run, so it is the only place where one filter is
     * enough.
     */
    Optional<RunRecord> find(String runId);

    /**
     * The run previously submitted under this key, within the caller's tenant.
     *
     * <p>Scoped even when there is no tenant context — the empty tenant stands in for it — because a key
     * promises "the same request, not a second one", and that promise is made by one tenant to itself.
     * An unscoped lookup would let a batch job collide with a company's key or, worse, hand it that
     * company's run. {@link #find} answers the other question (may I read this run) and is deliberately
     * broader for a context-less caller, because the startup sweep and an operator have to be able to
     * read every run.
     */
    Optional<RunRecord> findByIdempotencyKey(String idempotencyKey);

    /**
     * Runs in a given state, oldest first, at most {@code limit}.
     *
     * <p>Exists for one question: which runs are still {@code RUNNING} even though nothing is executing
     * them. A crashed process leaves exactly that, and the only way to find them is to ask the database —
     * the process that knew is gone.
     */
    List<RunRecord> byStatus(Status status, int limit);

    /** Inserts a new run; must fail if the id or the idempotency key already exists. */
    void insert(RunRecord run);

    /**
     * Updates an existing unfinished run. A missing or terminal run is an idempotency conflict.
     * Repositories that persist unpublished evidence should discard it on an `ALLOC_012` transition.
     */
    void update(RunRecord run);

    /**
     * Bulk-loads evidence in one call.
     *
     * <p>For importing an artefact produced elsewhere — an archive, a replay, a test. A run uses
     * {@link #openEvidence} instead, because it produces rows one at a time and cannot hold them.
     */
    void savePools(String runId, List<PoolRecord> pools);

    void saveLines(String runId, List<RunSink.LedgerLine> lines);

    void saveResults(String runId, List<RunSink.ResultLine> results);

    List<PoolRecord> pools(String runId);

    List<RunSink.LedgerLine> lines(String runId);

    /**
     * The ledger lines of a few target coordinates, in write order.
     *
     * <p>Exists because a result page needs the decision behind at most {@code size} coordinates, and
     * reading the whole ledger to answer that is a memory limit disguised as a query: a million-row run
     * would materialise a million objects to serve ten lines. The default implementation filters
     * {@link #lines(String)}, which is correct and still loads everything, so an implementation that cares
     * should override it with an indexed query.
     */
    default List<RunSink.LedgerLine> linesForTargets(String runId, java.util.Collection<String> targetKeys) {
        if (targetKeys == null || targetKeys.isEmpty()) {
            return List.of();
        }
        java.util.Set<String> wanted = new java.util.HashSet<>(targetKeys);
        List<RunSink.LedgerLine> out = new java.util.ArrayList<>();
        for (RunSink.LedgerLine line : lines(runId)) {
            if (wanted.contains(line.target())) {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * Every ledger line of one pool — all of its targets, in write order.
     *
     * <p>For pool-level audits. A service explanation can use the settlement order on each target's
     * own line.
     */
    default List<RunSink.LedgerLine> linesForPool(String runId, String stageId, String ruleId, String poolKey) {
        List<RunSink.LedgerLine> out = new java.util.ArrayList<>();
        for (RunSink.LedgerLine line : lines(runId)) {
            if (line.stage().equals(stageId) && line.rule().equals(ruleId) && line.pool().equals(poolKey)) {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * A page in write order with sequence numbers greater than {@code afterSeq}, starting at 0.
     * Repositories can assign sequence numbers with gaps.
     */
    List<RunSink.ResultLine> results(String runId, long afterSeq, int limit);

    /**
     * A page in write order, skipping exactly {@code offset} rows. Repositories that assign sparse
     * sequence numbers must override this method.
     */
    default List<RunSink.ResultLine> resultsAtOffset(String runId, long offset, int limit) {
        return results(runId, offset, limit);
    }

    /** Reads a published run in write order without loading the entire result set. */
    default void scanResults(String runId, int batchSize, Consumer<RunSink.ResultLine> consumer) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        long offset = 0;
        while (true) {
            List<RunSink.ResultLine> page = resultsAtOffset(runId, offset, batchSize);
            page.forEach(consumer);
            if (page.size() < batchSize) {
                return;
            }
            offset = Math.addExact(offset, page.size());
        }
    }

    int resultCount(String runId);
}
