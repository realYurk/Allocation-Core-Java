package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.Streams;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.AllocationInput;
import io.allocation.kernel.exec.CsvInput;
import io.allocation.kernel.exec.DriverRow;
import io.allocation.kernel.exec.Executor;
import io.allocation.kernel.exec.MemorySink;
import io.allocation.kernel.exec.PreviewLimits;
import io.allocation.kernel.exec.Row;
import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.exec.RunSummary;
import io.allocation.kernel.io.Digests;
import io.allocation.kernel.money.Apportion;
import io.allocation.kernel.money.Decimal;
import io.allocation.kernel.plan.Plan;
import io.allocation.kernel.plan.Planner;
import io.allocation.kernel.reconcile.CsvAmountRows;
import io.allocation.kernel.reconcile.ShardedReconciler;
import io.allocation.kernel.spec.AllocationRule;
import io.allocation.kernel.spec.AllocationSpec;
import io.allocation.kernel.spec.SpecCodec;
import io.allocation.kernel.spec.StageSpec;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The default service implementation: one rule, one input, one evidence chain.
 *
 * <p>Preview and full run share the same executor and therefore the same arithmetic — a preview that
 * agreed with a batch run because it was written twice would be an expensive way to learn nothing.
 *
 * <p>Each admitted run gets its own platform thread on Java 8. The admission limit bounds the number
 * of active runs. Further submissions are refused with {@code ALLOC_007}.
 *
 * <p>A run's evidence is written as it is produced, not collected and saved at the end: the sink forwards
 * each row to a {@link RunRepository.EvidenceWriter}, so the cost of a run is bounded by the rows the
 * executor holds for a stage, not by the size of its output. Progress is reported from the executor's own
 * loop between pool batches, which is why {@link #status(String)} can answer "620 of 1000 pools" while
 * the run is still going instead of answering zero until it ends.
 */
public final class DefaultAllocationTemplate implements AllocationTemplate, AutoCloseable {

    /** JDK logger, so the kernel keeps its zero-dependency promise and a host can still see failures. */
    private static final Logger LOG = Logger.getLogger(DefaultAllocationTemplate.class.getName());

    private final RunRepository repository;
    private final RuleResolver rules;
    private final Path workingDirectory;
    private final Semaphore admission;
    private final Semaphore previewAdmission;
    private final PreviewLimits previewLimits;
    private final AllocationListener listener;
    private final Object workerLifecycle = new Object();
    private volatile boolean closed;
    private long workerSequence;

    /** Local cancellation and progress exist only for runs holding an admission permit. */
    private final Map<String, LocalRun> localRuns = new ConcurrentHashMap<>();

    private enum RunPhase {
        CANCELLABLE, CANCEL_REQUESTED, FINALIZING
    }

    private static final class LocalRun {
        private final AtomicReference<RunPhase> phase = new AtomicReference<>(RunPhase.CANCELLABLE);
        private final AtomicReference<RunView.Progress> progress =
                new AtomicReference<>(new RunView.Progress(null, 0, 0, 0L));

        private boolean cancellationRequested() {
            return phase.get() == RunPhase.CANCEL_REQUESTED;
        }
    }

    public DefaultAllocationTemplate(RunRepository repository, RuleResolver rules, Path workingDirectory) {
        this(repository, rules, workingDirectory, 16);
    }

    public DefaultAllocationTemplate(RunRepository repository, RuleResolver rules, Path workingDirectory,
                                     int queueCapacity) {
        this(repository, rules, workingDirectory, queueCapacity, AllocationListener.noop());
    }

    /**
     * @param listener notified of every run's lifecycle; called on the run's own thread, never allowed to
     *                 break the run
     */
    public DefaultAllocationTemplate(RunRepository repository, RuleResolver rules, Path workingDirectory,
                                     int queueCapacity, AllocationListener listener) {
        this(repository, rules, workingDirectory, queueCapacity, listener, PreviewLimits.defaults());
    }

    public DefaultAllocationTemplate(RunRepository repository, RuleResolver rules, Path workingDirectory,
                                     int queueCapacity, AllocationListener listener, PreviewLimits previewLimits) {
        this.repository = repository;
        this.rules = rules;
        this.workingDirectory = workingDirectory.toAbsolutePath();
        this.admission = new Semaphore(queueCapacity);
        this.previewLimits = Objects.requireNonNull(previewLimits, "previewLimits");
        this.previewAdmission = new Semaphore(previewLimits.maxConcurrent());
        this.listener = listener == null ? AllocationListener.noop() : listener;
    }

    @Override
    public Preview preview(PreviewCommand command) {
        if (command.rows().size() > previewLimits.maxAmountRows()) {
            throw new AllocationException(ErrorCode.REQUEST_TOO_LARGE,
                    "preview accepts at most " + previewLimits.maxAmountRows() + " amount rows");
        }
        if (!previewAdmission.tryAcquire()) {
            throw new AllocationException(ErrorCode.REQUEST_TOO_LARGE,
                    "preview concurrency limit reached. Try again later or submit an asynchronous run");
        }
        try {
            return executePreview(command);
        } finally {
            previewAdmission.release();
        }
    }

    private Preview executePreview(PreviewCommand command) {
        RuleResolver.RuleDocument rule = rules.require(command.ruleCode());
        AllocationSpec spec = SpecCodec.parse(rule.json());
        Plan plan = Planner.compile(spec);
        AllocationInput input = command.input() == null
                ? previewInput(rule, spec, singleAmountDataset(spec), command.rows())
                : command.input();

        MemorySink sink = command.explain() ? MemorySink.resultsWithLedger() : MemorySink.resultsOnly();
        RunSummary summary = Executor.executePreview(plan, rule.sha256(), input, sink, previewLimits);

        Map<TraceKey, RunSink.LedgerLine> decisions = command.explain() ? decisions(sink.ledger()) : Collections.<TraceKey, RunSink.LedgerLine>emptyMap();
        List<Preview.AllocatedLine> lines = allocatedLines(spec, sink.results(), decisions);
        return new Preview(lines, new Preview.Conservation(new Money(summary.inputAmount(), spec.precision()),
                new Money(summary.outputAmount(), spec.precision()), summary.passed()), sink.warnings());
    }

    @Override
    public SubmitResult submit(RunCommand command) {
        RuleResolver.RuleDocument rule = rules.require(command.ruleCode());
        AllocationSpec spec = SpecCodec.parse(rule.json());
        Plan plan = Planner.compile(spec);

        // Share the input with the worker so CSV reads can verify the bytes against the submission's digest.
        AllocationInput input = inputFor(rule, spec, command.source());
        String requestDigest = requestDigest(rule, plan, command, input);
        String key = command.idempotencyKey();
        if (key != null) {
            Optional<RunRepository.RunRecord> existing = repository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                RunRepository.RunRecord record = existing.get();
                if (!record.requestSha256().equals(requestDigest)) {
                    throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                            "idempotency key " + key + " was used for a different rule, input or result policy");
                }
                // Reported, but marked as a replay: a host counting submissions per rule wants to see
                // retries, and a host counting work done wants to skip them. One event answers both.
                notify(new AllocationListener.Submitted(record.runId(), rule.code(), true,
                        System.currentTimeMillis()));
                return new SubmitResult(record.runId(), record.status(), true);
            }
        }
        if (closed) {
            throw new AllocationException(ErrorCode.SERVICE_CLOSED, "allocation service is closed");
        }
        if (!admission.tryAcquire()) {
            throw new AllocationException(ErrorCode.REQUEST_TOO_LARGE, "allocation queue is full");
        }
        RunRepository.RunRecord pending = new RunRepository.RunRecord(RunIds.next(), rule.code(), rule.sha256(),
                rule.json(), key, requestDigest, spec.precision(), RunRepository.Status.PENDING, 0L, 0L, 0, 0L,
                null, null, System.currentTimeMillis(), null);
        try {
            repository.insert(pending);
        } catch (RuntimeException e) {
            admission.release();
            // A concurrent submission with the same key won the insert: answer with the winner.
            if (key != null) {
                Optional<RunRepository.RunRecord> winner = repository.findByIdempotencyKey(key);
                if (winner.isPresent() && winner.get().requestSha256().equals(requestDigest)) {
                    notify(new AllocationListener.Submitted(winner.get().runId(), rule.code(), true,
                            System.currentTimeMillis()));
                    return new SubmitResult(winner.get().runId(), winner.get().status(), true);
                }
            }
            throw e;
        }
        // Registered before dispatch, so a cancel that arrives while the run is still queued is not lost,
        // and so the first poll of a queued run already has something to report.
        LocalRun local = new LocalRun();
        localRuns.put(pending.runId(), local);
        notify(new AllocationListener.Submitted(pending.runId(), rule.code(), false,
                System.currentTimeMillis()));
        try {
            startWorker(() -> {
                try {
                    executeRun(pending, rule, plan, command, input, local);
                } finally {
                    releaseLocalRun(pending.runId());
                }
            });
        } catch (RejectedExecutionException e) {
            String message = "allocation service closed before dispatching run " + pending.runId();
            AllocationException closed = new AllocationException(ErrorCode.SERVICE_CLOSED, message, e);
            try {
                RunRepository.Status terminal = finishWithoutPublishing(pending, local, closed);
                if (terminal != null) {
                    return new SubmitResult(pending.runId(), terminal, false);
                }
                throw closed;
            } finally {
                releaseLocalRun(pending.runId());
            }
        }
        return new SubmitResult(pending.runId(), RunRepository.Status.PENDING, false);
    }

    private void releaseLocalRun(String runId) {
        localRuns.remove(runId);
        admission.release();
    }

    @Override
    public boolean cancel(String runId) {
        LocalRun local = localRuns.get(runId);
        if (local == null || local.phase.get() != RunPhase.CANCELLABLE) {
            return false;
        }
        return repository.find(runId).filter(record -> !record.status().terminal()).isPresent()
                && local.phase.compareAndSet(RunPhase.CANCELLABLE, RunPhase.CANCEL_REQUESTED);
    }

    @Override
    public RunView status(String runId) {
        RunRepository.RunRecord record = requireRun(runId);
        long elapsed = (record.finishedAtEpochMs() == null ? System.currentTimeMillis()
                : record.finishedAtEpochMs()) - record.startedAtEpochMs();
        return new RunView(runId, record.status(), progressOf(record), record.startedAtEpochMs(),
                Math.max(0L, elapsed), record.status() == RunRepository.Status.FAILED ? record.failureCode() : null);
    }

    /**
     * Progress for a run: live while it is executing, recorded once it is over.
     *
     * <p>The two sources answer different questions. A finished run's figures are its record — pools it
     * wrote, rows it emitted — and they survive a restart because they were committed with the run. A
     * running run has no record yet, so without the live figure every poll of a ten-minute job would
     * report zero, which is indistinguishable from a hang.
     *
     * <p>The terminal branch does not read the pool evidence, and that is a deliberate half of the
     * answer: the count was written by the same counter that wrote the rows, so re-deriving it means a
     * table scan per poll. A UI refreshing a finished 100,000-pool run would pull 100,000 rows each time
     * to display a number the run row already holds. The cost of not reading is that an abandoned run
     * (process killed between committing evidence and recording the counts) reports what its record says
     * — zero — rather than what its orphaned evidence would suggest; a run in that state is already
     * marked {@code ALLOC_012} and is not something a progress bar can help with.
     */
    private RunView.Progress progressOf(RunRepository.RunRecord record) {
        if (record.status().terminal()) {
            // No stage id: these are the run's own totals, summed over every stage. Both counts come from
            // the same place, so a terminal run is 100% of itself by construction and can never report
            // more completed pools than it has.
            return new RunView.Progress(null, record.poolCount(), record.poolCount(), record.rowCount());
        }
        LocalRun local = localRuns.get(record.runId());
        if (local != null) {
            return local.progress.get();
        }
        // Executing in another process (or queued and never picked up): the only evidence available is
        // what that process has already committed.
        return new RunView.Progress(null, repository.pools(record.runId()).size(), record.poolCount(),
                record.rowCount());
    }

    @Override
    public RunResult await(String runId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            RunRepository.RunRecord record = requireRun(runId);
            if (record.status().terminal()) {
                return result(runId, 1, 1);
            }
            if (System.nanoTime() > deadline) {
                throw new AllocationException(ErrorCode.TIMEOUT, "run " + runId + " still " + record.status());
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AllocationException(ErrorCode.INTERNAL, "interrupted while waiting for " + runId, e);
            }
        }
    }

    @Override
    public RunResult result(String runId, int page, int size) {
        RunRepository.RunRecord record = requirePublished(runId);
        if (page < 1 || size < 1) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "page and size must be at least 1");
        }
        AllocationSpec spec = specOf(record);
        long offset = (page - 1L) * size;
        int total = repository.resultCount(runId);
        List<RunSink.ResultLine> rows = offset >= total ? Collections.emptyList() : repository.resultsAtOffset(runId, offset, size);
        Set<String> targets = new LinkedHashSet<>();
        for (RunSink.ResultLine line : rows) {
            targets.add(line.coord().key());
        }
        Map<TraceKey, RunSink.LedgerLine> decisions = targets.isEmpty() ? Collections.<TraceKey, RunSink.LedgerLine>emptyMap()
                : decisions(repository.linesForTargets(runId, targets));
        List<Preview.AllocatedLine> lines = allocatedLines(spec, rows, decisions);
        return new RunResult(runId, record.status(), lines, new Preview.Conservation(
                new Money(record.inputAmount(), spec.precision()),
                new Money(record.outputAmount(), spec.precision()),
                record.inputAmount() == record.outputAmount()),
                page, size, total);
    }

    @Override
    public Explain explain(String runId, Map<String, String> coord) {
        RunRepository.RunRecord record = requirePublished(runId);
        AllocationSpec spec = specOf(record);
        String[] members = new String[spec.dimensions().size()];
        for (int i = 0; i < members.length; i++) {
            String name = spec.dimensions().get(i);
            members[i] = coord.get(name);
            if (members[i] == null) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "coord is missing dimension " + name);
            }
        }
        String key = new Coord(members).key();
        List<Explain.Step> steps = new ArrayList<>();
        for (RunSink.LedgerLine line : repository.linesForTargets(runId, Collections.singleton(key))) {
            if (!line.target().equals(key)) {
                continue;
            }
            steps.add(new Explain.Step(line.stage(), line.rule(), line.pool(),
                    new Money(line.poolAmount(), spec.precision()), new Money(line.shareAmount(), spec.precision()),
                    line.driverWeight(), line.driverDenominator(), remainderRank(line), gotResidual(line),
                    new Money(line.allocatedAmount(), spec.precision())));
        }
        return new Explain(runId, coord, record.ruleSha256(), steps);
    }

    @Override
    public ReconcileOutcome reconcile(ReconcileCommand command) {
        RunRepository.RunRecord record = requirePublished(command.runId());
        AllocationSpec spec = specOf(record);
        long tolerance = Decimal.parseScaled(command.tolerance(), spec.precision());
        ShardedReconciler.Options options = ShardedReconciler.Options.of(spec.dimensions(), spec.precision())
                .withTolerance(tolerance)
                .withDuplicates(command.duplicates());

        Path runReports = workingDirectory.resolve("reconcile").resolve(command.runId());
        try {
            RepositoryAmountRows actual = new RepositoryAmountRows(repository, command.runId());
            CsvAmountRows reference = new CsvAmountRows(command.reference(), spec.dimensions(), spec.precision());
            ShardedReconciler.Summary summary = ShardedReconciler.compareVersioned(actual, reference, options, runReports);
            return new ReconcileOutcome(summary, summary.differences().toString());
        } catch (IOException e) {
            throw new AllocationException(ErrorCode.INTERNAL,
                    "cannot reconcile run " + command.runId() + " against " + command.reference(), e);
        }
    }

    @Override
    public void close() {
        synchronized (workerLifecycle) {
            closed = true;
        }
    }

    private void startWorker(Runnable task) {
        synchronized (workerLifecycle) {
            if (closed) {
                throw new RejectedExecutionException("allocation service is closed");
            }
            // A fresh thread inherits the submitting host's context for this run only.
            Thread worker = new Thread(task, "allocation-run-" + workerSequence++);
            worker.setDaemon(true);
            worker.start();
        }
    }

    // ---------------------------------------------------------------- execution

    private void executeRun(RunRepository.RunRecord pending, RuleResolver.RuleDocument rule,
                            Plan plan, RunCommand command, AllocationInput data, LocalRun local) {
        try {
            if (local.cancellationRequested()) {
                throw new AllocationException(ErrorCode.CANCELLED, "run cancelled before execution");
            }
            repository.update(pending.withStatus(RunRepository.Status.RUNNING));
            notify(new AllocationListener.Started(pending.runId(), System.currentTimeMillis()));
            RunRepository.RunRecord published = repository.writeAndPublish(pending.runId(), writer -> {
                RepositorySink sink = new RepositorySink(writer, command.options().retainResultLines());
                RunSummary summary = Executor.execute(plan, rule.sha256(), data, sink,
                        new Executor.Options(command.options().workers(),
                                command.options().failOnMissingTarget(), command.options().maxRowsInMemory()),
                        local::cancellationRequested,
                        (stageId, totalPools, completedPools, rows) -> local.progress.set(
                                new RunView.Progress(stageId, completedPools, totalPools, rows)));

                // This is inside the writer callback, before the repository can commit any publication.
                if (!local.phase.compareAndSet(RunPhase.CANCELLABLE, RunPhase.FINALIZING)) {
                    throw new AllocationException(ErrorCode.CANCELLED, "run cancelled before publication");
                }
                // The executor counts amounts once across the DAG, including multi-stage rules.
                return pending.published(summary.inputAmount(), summary.outputAmount(),
                        (int) sink.poolRows(), sink.resultRows(), System.currentTimeMillis());
            });
            notify(new AllocationListener.Published(published.runId(), published.inputAmount(), published.outputAmount(),
                    published.poolCount(), published.rowCount(), published.finishedAtEpochMs()));
        } catch (RuntimeException failure) {
            finishWithoutPublishing(pending, local, failure);
        }
    }

    /** Returns the persisted terminal state, or null if the repository could not record it. */
    private RunRepository.Status finishWithoutPublishing(RunRepository.RunRecord pending, LocalRun local,
                                                        RuntimeException failure) {
        RunPhase previous = local.phase.getAndSet(RunPhase.FINALIZING);
        if (previous == RunPhase.CANCEL_REQUESTED
                || failure instanceof AllocationException && ((AllocationException) failure).code() == ErrorCode.CANCELLED) {
            try {
                long finishedAt = System.currentTimeMillis();
                repository.update(pending.cancelled(finishedAt));
                notify(new AllocationListener.Cancelled(pending.runId(), finishedAt));
                return RunRepository.Status.CANCELLED;
            } catch (RuntimeException persistenceFailure) {
                failure = persistenceFailure;
            }
        }
        ErrorCode code = failure instanceof AllocationException
                ? ((AllocationException) failure).code() : ErrorCode.INTERNAL;
        String message = failure instanceof AllocationException ? failure.getMessage() : failure.toString();
        return recordFailure(pending, code, truncate(message), failure) ? RunRepository.Status.FAILED : null;
    }

    /**
     * Tells the listener about an event, and survives whatever the listener does with it.
     *
     * <p>A listener is host code running inside the engine's own thread. If it throws, the run it was
     * observing must not be the thing that dies — so the exception is logged and dropped. Swallowing an
     * exception is normally the wrong call; here the alternative is a metrics exporter taking down
     * allocations, which is a strictly worse failure.
     */
    private void notify(AllocationListener.Event event) {
        if (listener == AllocationListener.noop()) {
            return;
        }
        try {
            listener.on(event);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING,
                    "allocation listener failed on " + event.getClass().getSimpleName() + " for run "
                            + event.runId() + ": " + e, e);
        }
    }

    /**
     * Marks the run failed, without letting a broken repository hide the reason the run failed.
     *
     * <p>If the database is unavailable at this point the update throws, and the original cause would be
     * lost to an uncaught exception on a virtual thread that nothing is watching. Recording that the
     * record could not be recorded is the only thing left to do, and it goes to the JDK logger because
     * the kernel carries no logging dependency.
     */
    private boolean recordFailure(RunRepository.RunRecord pending, ErrorCode code, String message,
                                  RuntimeException cause) {
        boolean recorded = false;
        try {
            repository.update(pending.failed(code.code(), message, System.currentTimeMillis()));
            recorded = true;
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE,
                    "run " + pending.runId() + " failed with " + code.code() + " and could not be marked failed: " + e,
                    cause);
        }
        notify(new AllocationListener.Failed(pending.runId(), code, message, System.currentTimeMillis()));
        return recorded;
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 500 ? text : text.substring(0, 500);
    }

    // ---------------------------------------------------------------- inputs

    private static String singleAmountDataset(AllocationSpec spec) {
        if (spec.amountDatasets().size() != 1) {
            throw new AllocationException(ErrorCode.RULE_INVALID,
                    "preview requires a rule with exactly one amount dataset, found " + spec.amountDatasets().size());
        }
        return spec.amountDatasets().keySet().iterator().next();
    }

    private static AllocationInput inputFor(RuleResolver.RuleDocument rule, AllocationSpec spec, AmountSource source) {
        if (source instanceof AmountSource.Csv) {
            return CsvInput.of(((AmountSource.Csv) source).baseDirectory(), spec);
        }
        if (source instanceof AmountSource.Custom) {
            return ((AmountSource.Custom) source).input();
        }
        AmountSource.InMemory memory = (AmountSource.InMemory) source;
        return previewInput(rule, spec, singleAmountDataset(spec), memory.rows());
    }

    private static AllocationInput previewInput(RuleResolver.RuleDocument rule, AllocationSpec spec,
                                                String dataset, List<AmountRow> rows) {
        List<Row> built = new ArrayList<>(rows.size());
        int ordinal = 0;
        for (AmountRow row : rows) {
            String[] members = new String[spec.dimensions().size()];
            for (int i = 0; i < members.length; i++) {
                String name = spec.dimensions().get(i);
                String value = row.coord().get(name);
                if (value == null) {
                    throw new AllocationException(ErrorCode.RULE_INVALID,
                            "row " + ordinal + " is missing dimension " + name);
                }
                members[i] = value;
            }
            built.add(new Row(new Coord(members), row.amount().unitsAt(spec.precision()),
                    new String[]{Integer.toString(++ordinal)}));
        }
        return new PreviewInput(CsvInput.of(rule.baseDirectory(), spec), dataset, built);
    }

    /**
     * Replaces one dataset with rows held in memory and delegates everything else to the file input.
     *
     * <p>Drivers still come from the rule's own datasets: a preview asks "what would this rule do with
     * these amounts", not "what would it do with made-up weights".
     */
    private static final class PreviewInput implements AllocationInput {
        private final AllocationInput delegate;
        private final String dataset;
        private final List<Row> rows;

        private PreviewInput(AllocationInput delegate, String dataset, List<Row> rows) {
            this.delegate = delegate;
            this.dataset = dataset;
            this.rows = rows;
        }

        public AllocationInput delegate() {
            return delegate;
        }

        public String dataset() {
            return dataset;
        }

        public List<Row> rows() {
            return rows;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            PreviewInput other = (PreviewInput) object;
            return Objects.equals(delegate, other.delegate)
                    && Objects.equals(dataset, other.dataset)
                    && Objects.equals(rows, other.rows);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(delegate);
            hash = 31 * hash + Objects.hashCode(dataset);
            hash = 31 * hash + Objects.hashCode(rows);
            return hash;
        }

        @Override
        public String toString() {
            return "PreviewInput[delegate=" + delegate
                    + ", dataset=" + dataset
                    + ", rows=" + rows + ']';
        }

        @Override
        public List<Row> readAmounts(String name) {
            return dataset.equals(name) ? rows : delegate.readAmounts(name);
        }

        @Override
        public List<DriverRow> readDrivers(String name, String weightField) {
            return delegate.readDrivers(name, weightField);
        }

        @Override
        public void forEachDriver(String name, String weightField, Consumer<DriverRow> consumer) {
            delegate.forEachDriver(name, weightField, consumer);
        }

        @Override
        public String fingerprint(String name, String weightField) {
            return weightField == null && dataset.equals(name) ? null : delegate.fingerprint(name, weightField);
        }
    }

    // ---------------------------------------------------------------- explanation

    private static final class TraceKey {
        private final String stage;
        private final String target;
        private final String rowId;

        private TraceKey(String stage, String target, String rowId) {
            this.stage = stage;
            this.target = target;
            this.rowId = rowId;
        }

        public String stage() {
            return stage;
        }

        public String target() {
            return target;
        }

        public String rowId() {
            return rowId;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            TraceKey other = (TraceKey) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(target, other.target)
                    && Objects.equals(rowId, other.rowId);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(target);
            hash = 31 * hash + Objects.hashCode(rowId);
            return hash;
        }

        @Override
        public String toString() {
            return "TraceKey[stage=" + stage
                    + ", target=" + target
                    + ", rowId=" + rowId + ']';
        }

    }

    private static Map<TraceKey, RunSink.LedgerLine> decisions(List<RunSink.LedgerLine> ledger) {
        Map<TraceKey, RunSink.LedgerLine> decisions = new HashMap<>();
        for (RunSink.LedgerLine line : ledger) {
            decisions.put(new TraceKey(line.stage(), line.target(), line.targetRowId()), line);
        }
        return decisions;
    }

    private static int remainderRank(RunSink.LedgerLine line) {
        return Math.abs(line.settlementOrder()) - 1;
    }

    private static boolean gotResidual(RunSink.LedgerLine line) {
        return line.settlementOrder() == 0
                ? Apportion.receivedResidual(line.shareAmount(), line.driverWeight(), line.driverDenominator(),
                        line.allocatedAmount())
                : line.settlementOrder() < 0;
    }

    private static List<Preview.AllocatedLine> allocatedLines(AllocationSpec spec, List<RunSink.ResultLine> rows,
                                                              Map<TraceKey, RunSink.LedgerLine> decisions) {
        List<Preview.AllocatedLine> lines = new ArrayList<>(rows.size());
        for (RunSink.ResultLine row : rows) {
            RunSink.LedgerLine line = decisions.isEmpty() ? null
                    : decisions.get(new TraceKey(row.stage(), row.coord().key(), row.rowId()));
            Preview.ShareTrace trace = line == null ? null : new Preview.ShareTrace(
                    new Money(line.poolAmount(), spec.precision()), line.driverWeight(), line.driverDenominator(),
                    remainderRank(line), gotResidual(line));
            lines.add(new Preview.AllocatedLine(coord(row, spec.dimensions()), new Money(row.amount(), spec.precision()),
                    trace));
        }
        return lines;
    }

    private static Map<String, String> coord(RunSink.ResultLine line, List<String> dimensions) {
        Map<String, String> coord = new LinkedHashMap<>();
        for (int i = 0; i < dimensions.size(); i++) {
            coord.put(dimensions.get(i), line.coord().memberOrEmpty(i));
        }
        return coord;
    }

    /**
     * The rule a run executed, not the rule its code happens to name today.
     *
     * <p>This used to be {@code SpecCodec.parse(rules.require(record.ruleCode()).json())}: the digest in
     * the run record was recorded and never read, and the document was looked up by code. That is wrong
     * in three ways a caller cannot see:
     *
     * <ul>
     *   <li>A rule republished with a different {@code precision} makes every stored integer print at the
     *       wrong magnitude. The numbers do not change; the comma moves.</li>
     *   <li>Reordered dimensions relabel every coordinate, so a share is attributed to the wrong cost
     *       centre — the one failure mode that is worse than an error message.</li>
     *   <li>A rule retired, renamed or moved makes its own history unreadable.</li>
     * </ul>
     *
     * <p>The document therefore travels with the run, and the digest is verified rather than trusted: a
     * row edited by hand with a SQL client is caught here instead of being rendered as an authoritative
     * answer. Rows written before the column existed have no document, and are resolved by code — with
     * the same digest check, which is what makes the migration loud rather than silent.
     */
    private AllocationSpec specOf(RunRepository.RunRecord record) {
        String json = record.ruleJson();
        if (json == null) {
            RuleResolver.RuleDocument current = rules.require(record.ruleCode());
            if (!current.sha256().equals(record.ruleSha256())) {
                throw new AllocationException(ErrorCode.RULE_DIGEST_MISMATCH,
                        "rule " + record.ruleCode() + " has changed since run " + record.runId()
                                + " executed it (recorded " + record.ruleSha256() + ", current "
                                + current.sha256() + "), and the run did not store its own copy");
            }
            return SpecCodec.parse(current.json());
        }
        String actual = SpecCodec.sha256Hex(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (!actual.equals(record.ruleSha256())) {
            throw new AllocationException(ErrorCode.RULE_DIGEST_MISMATCH,
                    "the rule stored with run " + record.runId() + " does not hash to the digest the run "
                            + "recorded (recorded " + record.ruleSha256() + ", found " + actual + ")");
        }
        return SpecCodec.parse(json);
    }

    /**
     * The one place a caller-supplied run id becomes a run.
     *
     * <p>Every read path goes through here — status, await, result, explain, reconcile — which is what
     * makes it the right place for the tenant filter to bite: the repository decides whether a run is
     * visible, this method decides that an invisible run is an error, and nothing below it can be reached
     * without both. It is also why {@code ALLOC_014} exists instead of reusing a validation code: "no such
     * run" is a 404, and a caller told "invalid rule" would spend an afternoon on its rule.
     */
    private RunRepository.RunRecord requireRun(String runId) {
        return repository.find(runId).orElseThrow(() -> new AllocationException(ErrorCode.RUN_NOT_FOUND,
                "unknown run " + runId));
    }

    private RunRepository.RunRecord requirePublished(String runId) {
        RunRepository.RunRecord record = requireRun(runId);
        if (record.status() != RunRepository.Status.PUBLISHED) {
            throw new AllocationException(ErrorCode.RESULT_NOT_PUBLISHED
                    , "run " + runId + " is " + record.status());
        }
        return record;
    }

    /**
     * Identity of a submission: rule bytes plus the contents of every dataset it reads.
     *
     * <p>An earlier version hashed the source <em>directory</em> for file input. That was wrong in a way
     * no test caught until one did: re-exporting {@code amounts.csv} into the same directory produced the
     * same digest, so resubmitting with the same idempotency key returned the previous run's answer for
     * different numbers. Idempotency is a promise about the request, and a request is its data.
     *
     * <p>The CSV encoding remains readable as previously stored. Its file fingerprints are fixed-width
     * hex strings. Java-supplied inputs use framed fields because their fingerprints may be opaque.
     */
    private static String requestDigest(RuleResolver.RuleDocument rule, Plan plan, RunCommand command,
                                        AllocationInput input) {
        StringBuilder sb = new StringBuilder(256);
        boolean csv = command.source() instanceof AmountSource.Csv;
        PreviewInput memory = input instanceof PreviewInput ? (PreviewInput) input : null;
        if (!csv) {
            sb.append(memory == null ? "allocation-custom/2\n" : "allocation-memory/2\n");
        }
        sb.append("rule:").append(rule.sha256());
        List<String> missing = new ArrayList<>();

        AllocationSpec spec = plan.spec();
        List<String> amountNames = new ArrayList<>(spec.amountDatasets().keySet());
        Collections.sort(amountNames);
        for (String dataset : amountNames) {
            String fingerprint = memory == null ? input.fingerprint(dataset, null) : rowsDigest(memory.rows());
            sb.append("\namounts:");
            appendRequestField(sb, dataset, csv);
            sb.append('=');
            appendRequestField(sb, fingerprint, csv);
            if (fingerprint == null && plan.outgoing().containsKey(dataset)) {
                missing.add(dataset);
            }
        }

        Map<DriverField, Boolean> references = new TreeMap<>(
                Comparator.comparing(DriverField::dataset).thenComparing(DriverField::field));
        for (StageSpec stage : spec.stages()) {
            for (AllocationRule allocation : stage.allocations()) {
                DriverField reference = new DriverField(String.valueOf(allocation.driverDataset()),
                        String.valueOf(allocation.weightField()));
                references.merge(reference,
                        stage.allocates() && allocation.isEnabled(), Boolean::logicalOr);
            }
        }
        for (Map.Entry<DriverField, Boolean> entry : references.entrySet()) {
            String dataset = entry.getKey().dataset();
            String field = entry.getKey().field();
            String fingerprint = input.fingerprint(dataset, field);
            sb.append("\ndrivers:");
            appendRequestField(sb, dataset, csv);
            sb.append('.');
            appendRequestField(sb, field, csv);
            sb.append('=');
            appendRequestField(sb, fingerprint, csv);
            if (fingerprint == null && entry.getValue()) {
                missing.add(dataset + "." + field);
            }
        }
        if (command.idempotencyKey() != null && !missing.isEmpty()) {
            throw new AllocationException(ErrorCode.IDEMPOTENCY_UNVERIFIABLE,
                    "idempotency key " + command.idempotencyKey() + " needs a fingerprint for "
                            + String.join(", ", missing));
        }
        String dataDigest = csv ? SpecCodec.sha256Hex(sb.toString()) : digestOf(out -> out.writeChars(sb.toString()));
        RunCommand.Options options = command.options();
        if (options.retainResultLines() && !options.failOnMissingTarget()) {
            // Keep the legacy digest for the default policy so those stored runs can still replay.
            return dataDigest;
        }
        return SpecCodec.sha256Hex("allocation-execution-policy/1\n" + dataDigest + "\n"
                + options.retainResultLines() + "\n" + options.failOnMissingTarget());
    }

    private static final class DriverField {
        private final String dataset;
        private final String field;

        private DriverField(String dataset, String field) {
            this.dataset = dataset;
            this.field = field;
        }

        public String dataset() {
            return dataset;
        }

        public String field() {
            return field;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            DriverField other = (DriverField) object;
            return Objects.equals(dataset, other.dataset)
                    && Objects.equals(field, other.field);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(dataset);
            hash = 31 * hash + Objects.hashCode(field);
            return hash;
        }

        @Override
        public String toString() {
            return "DriverField[dataset=" + dataset
                    + ", field=" + field + ']';
        }

    }

    private static void appendRequestField(StringBuilder out, String value, boolean csv) {
        if (csv) {
            out.append(Objects.toString(value, "absent"));
        } else if (value == null) {
            out.append("-1:");
        } else {
            out.append(value.length()).append(':').append(value);
        }
    }

    /** Hashes the exact source rows in rule dimension order and at the rule's money precision. */
    private static String rowsDigest(List<Row> rows) {
        return digestOf(out -> {
            out.writeInt(rows.size());
            for (Row row : rows) {
                Coord coord = row.coord();
                for (int i = 0; i < coord.size(); i++) {
                    String member = coord.member(i);
                    out.writeInt(member.length());
                    out.writeChars(member);
                }
                out.writeLong(row.amount());
            }
        });
    }

    @FunctionalInterface
    private interface DigestInput {
        void writeTo(DataOutputStream out) throws IOException;
    }

    private static String digestOf(DigestInput input) {
        MessageDigest digest = Digests.sha256();
        try (DataOutputStream out = new DataOutputStream(new DigestOutputStream(Streams.discardOutput(), digest))) {
            input.writeTo(out);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return Digests.hex(digest.digest());
    }
}
