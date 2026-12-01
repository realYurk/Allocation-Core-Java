package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.ImmutableCollections;

import java.util.List;

/**
 * Closes runs whose process is gone.
 *
 * <p>A run is created before it executes and updated exactly once to a terminal state. That is the right
 * ordering — a crashed process then leaves a visibly unfinished run instead of a missing one — but it
 * leaves the record saying {@code RUNNING} forever, and a caller polling it has no way to learn that
 * nobody is working on it. Nothing inside the engine can fix that: the thread that would have written the
 * failure is the one that died.
 *
 * <h2>Why this takes a cutoff rather than deciding for itself</h2>
 * The only thing this process can know for certain is that <em>it</em> is not running a given run. In a
 * single-instance deployment "started before this process booted" is therefore a proof of abandonment. In
 * a multi-instance deployment it is not: another instance may have started that run a minute before this
 * one, and it is still working. So the cutoff is a parameter, and the caller is the only party that knows
 * which of the two situations it is in. A convenience that guessed would sometimes kill a live run's
 * record, and there is no undo for that.
 *
 * <h2>Why the count is checked, not assumed</h2>
 * {@link RunRepository#update} applies a terminal transition only while the row is still
 * {@code PENDING}/{@code RUNNING} (D-015). A run that finished between the query and the update is
 * therefore untouched, and reporting it as abandoned would be a lie about someone else's successful work.
 * Each candidate is re-read and counted only if it now carries this method's own failure code.
 */
public final class RunRecovery {

    /** Maximum candidates per state in one batch. */
    public static final int DEFAULT_LIMIT = 1_000;
    private static final List<RunRepository.Status> UNFINISHED =
            ImmutableCollections.list(RunRepository.Status.RUNNING, RunRepository.Status.PENDING);

    static final String MESSAGE =
            "abandoned: the process that owned this run stopped before it finished; resubmit to compute it";

    private RunRecovery() {
    }

    /**
     * Marks runs that started before the cutoff, and have not finished, as abandoned.
     *
     * <p>Both non-terminal states are swept. A {@code RUNNING} row means the process died mid-run; a
     * {@code PENDING} row means it died with the run still queued. Nothing will ever pick either up —
     * dispatch is a virtual thread in the process that accepted them — so both are equally stuck, and
     * treating {@code PENDING} as "about to start" would leave the more common of the two behind.
     *
     * @param repository          store holding the runs
     * @param startedBeforeEpochMs a run must have started strictly before this instant to qualify;
     *                             pass this process's own boot time in a single-instance deployment
     * @param limit               candidates to examine per state
     * @return how many runs were actually transitioned
     */
    public static int abandonInterrupted(RunRepository repository, long startedBeforeEpochMs, int limit) {
        requirePositiveLimit(limit);
        int abandoned = 0;
        for (RunRepository.Status status : UNFINISHED) {
            abandoned = Math.addExact(abandoned,
                    abandonBatch(repository, candidates(repository, status, startedBeforeEpochMs, limit)));
        }
        return abandoned;
    }

    /** Convenience with {@link #DEFAULT_LIMIT}. */
    public static int abandonInterrupted(RunRepository repository, long startedBeforeEpochMs) {
        return abandonInterrupted(repository, startedBeforeEpochMs, DEFAULT_LIMIT);
    }

    /** Drains the backlog in bounded batches using the same cutoff for every pass. */
    public static int abandonAllInterrupted(RunRepository repository, long startedBeforeEpochMs, int batchSize) {
        requirePositiveLimit(batchSize);
        int abandoned = 0;
        for (RunRepository.Status status : UNFINISHED) {
            String previousHead = null;
            while (true) {
                List<RunRepository.RunRecord> batch = candidates(repository, status, startedBeforeEpochMs, batchSize);
                if (batch.isEmpty()) {
                    break;
                }
                String head = batch.get(0).runId();
                if (head.equals(previousHead)) {
                    throw new AllocationException(ErrorCode.INTERNAL,
                            "interrupted run recovery did not advance past " + head);
                }
                abandoned = Math.addExact(abandoned, abandonBatch(repository, batch));
                if (batch.size() < batchSize) {
                    break;
                }
                previousHead = head;
            }
        }
        return abandoned;
    }

    /** Drains the backlog with batches of {@link #DEFAULT_LIMIT}. */
    public static int abandonAllInterrupted(RunRepository repository, long startedBeforeEpochMs) {
        return abandonAllInterrupted(repository, startedBeforeEpochMs, DEFAULT_LIMIT);
    }

    private static void requirePositiveLimit(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
    }

    private static List<RunRepository.RunRecord> candidates(RunRepository repository, RunRepository.Status status,
                                                            long cutoff, int limit) {
        List<RunRepository.RunRecord> eligible = new java.util.ArrayList<>();
        for (RunRepository.RunRecord record : repository.byStatus(status, limit)) {
            if (record.startedAtEpochMs() >= cutoff) {
                break;
            }
            eligible.add(record);
        }
        return eligible;
    }

    private static int abandonBatch(RunRepository repository, List<RunRepository.RunRecord> batch) {
        int abandoned = 0;
        for (RunRepository.RunRecord record : batch) {
            try {
                repository.update(record.failed(ErrorCode.ABANDONED.code(), MESSAGE, System.currentTimeMillis()));
            } catch (AllocationException failure) {
                if (failure.code() == ErrorCode.IDEMPOTENCY_CONFLICT
                        && repository.find(record.runId()).map(run -> run.status().terminal()).orElse(true)) {
                    continue;
                }
                throw failure;
            }
            if (repository.find(record.runId()).filter(RunRepository.RunRecord::isAbandoned).isPresent()) {
                abandoned++;
            }
        }
        return abandoned;
    }
}
