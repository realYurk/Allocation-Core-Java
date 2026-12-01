package io.allocation.kernel.service;

import io.allocation.kernel.reconcile.ShardedReconciler;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * What a caller can ask the engine to do.
 *
 * <p>The interface exists so a host can substitute a decorator — authorisation, metrics, a dry-run
 * switch — without subclassing the implementation. Everything here is expressed in already-scaled
 * amounts and rule codes; there is no file path or SQL in the contract.
 */
public interface AllocationTemplate {

    /** Computes the result for a few thousand rows without persisting anything. */
    Preview preview(PreviewCommand command);

    /** Queues a full run and returns immediately. */
    SubmitResult submit(RunCommand command);

    RunView status(String runId);

    /** Waits for a run to finish, up to the given timeout. */
    RunResult await(String runId, Duration timeout);

    /** One page of published results. */
    RunResult result(String runId, int page, int size);

    /** The decision chain for one coordinate. */
    Explain explain(String runId, Map<String, String> coord);

    /** Compares a published run against an independent reference file. */
    ReconcileOutcome reconcile(ReconcileCommand command);

    /**
     * Asks a queued or running run to stop.
     *
     * <p>The engine checks for cancellation between pool batches and before publication. A run that
     * has begun finalizing, already accepted cancellation, belongs to another process, or is invisible
     * to the caller returns {@code false}.
     *
     * @return {@code true} if the cancellation was accepted and will be recorded as {@code CANCELLED}
     *         when the repository is available
     */
    boolean cancel(String runId);

    /**
     * Submission receipt.
     */
    final class SubmitResult {
        private final String runId;
        private final RunRepository.Status status;
        private final boolean idempotentReplay;

        /**
         * @param idempotentReplay true when the key had already been used and nothing was recomputed
         */
        public SubmitResult(String runId, RunRepository.Status status, boolean idempotentReplay) {
            this.runId = runId;
            this.status = status;
            this.idempotentReplay = idempotentReplay;
        }

        public String runId() {
            return runId;
        }

        public RunRepository.Status status() {
            return status;
        }

        public boolean idempotentReplay() {
            return idempotentReplay;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            SubmitResult other = (SubmitResult) object;
            return Objects.equals(runId, other.runId)
                    && Objects.equals(status, other.status)
                    && idempotentReplay == other.idempotentReplay;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(runId);
            hash = 31 * hash + Objects.hashCode(status);
            hash = 31 * hash + Boolean.hashCode(idempotentReplay);
            return hash;
        }

        @Override
        public String toString() {
            return "SubmitResult[runId=" + runId
                    + ", status=" + status
                    + ", idempotentReplay=" + idempotentReplay + ']';
        }

    }

    /**
     * Result of a comparison.
     */
    final class ReconcileOutcome {
        private final ShardedReconciler.Summary summary;
        private final String differencesPath;

        /**
         * @param summary         per-coordinate outcome, totals and the SHA-256 of both sides
         * @param differencesPath where the difference file was written; it contains only the header on a match
         */
        public ReconcileOutcome(ShardedReconciler.Summary summary, String differencesPath) {
            this.summary = summary;
            this.differencesPath = differencesPath;
        }

        public ShardedReconciler.Summary summary() {
            return summary;
        }

        public String differencesPath() {
            return differencesPath;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ReconcileOutcome other = (ReconcileOutcome) object;
            return Objects.equals(summary, other.summary)
                    && Objects.equals(differencesPath, other.differencesPath);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(summary);
            hash = 31 * hash + Objects.hashCode(differencesPath);
            return hash;
        }

        @Override
        public String toString() {
            return "ReconcileOutcome[summary=" + summary
                    + ", differencesPath=" + differencesPath + ']';
        }

    }
}
