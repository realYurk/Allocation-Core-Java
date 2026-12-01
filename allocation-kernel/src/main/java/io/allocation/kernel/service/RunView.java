package io.allocation.kernel.service;

import java.util.Objects;

/**
 * The state of a run, as a poller sees it.
 */
public final class RunView {
    private final String runId;
    private final RunRepository.Status status;
    private final Progress progress;
    private final long startedAtEpochMs;
    private final long elapsedMs;
    private final String failureCode;

    /**
     * @param startedAtEpochMs wall clock at submission
     * @param elapsedMs        time since submission
     * @param failureCode      persisted failure code, when available for a failed run
     */
    public RunView(
            String runId,
            RunRepository.Status status,
            Progress progress,
            long startedAtEpochMs,
            long elapsedMs,
            String failureCode) {
        this.runId = runId;
        this.status = status;
        this.progress = progress;
        this.startedAtEpochMs = startedAtEpochMs;
        this.elapsedMs = elapsedMs;
        this.failureCode = failureCode;
    }

    public String runId() {
        return runId;
    }

    public RunRepository.Status status() {
        return status;
    }

    public Progress progress() {
        return progress;
    }

    public long startedAtEpochMs() {
        return startedAtEpochMs;
    }

    public long elapsedMs() {
        return elapsedMs;
    }

    public String failureCode() {
        return failureCode;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        RunView other = (RunView) object;
        return Objects.equals(runId, other.runId)
                && Objects.equals(status, other.status)
                && Objects.equals(progress, other.progress)
                && startedAtEpochMs == other.startedAtEpochMs
                && elapsedMs == other.elapsedMs
                && Objects.equals(failureCode, other.failureCode);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(runId);
        hash = 31 * hash + Objects.hashCode(status);
        hash = 31 * hash + Objects.hashCode(progress);
        hash = 31 * hash + Long.hashCode(startedAtEpochMs);
        hash = 31 * hash + Long.hashCode(elapsedMs);
        hash = 31 * hash + Objects.hashCode(failureCode);
        return hash;
    }

    @Override
    public String toString() {
        return "RunView[runId=" + runId
                + ", status=" + status
                + ", progress=" + progress
                + ", startedAtEpochMs=" + startedAtEpochMs
                + ", elapsedMs=" + elapsedMs
                + ", failureCode=" + failureCode + ']';
    }

    public RunView(String runId, RunRepository.Status status, Progress progress, long startedAtEpochMs,
                   long elapsedMs) {
        this(runId, status, progress, startedAtEpochMs, elapsedMs, null);
    }

    /**
     * Coarse progress, scoped to one stage.
     *
     * <p>{@code stageId} is the stage the two pool counters belong to. It is {@code null} when the numbers
     * describe the whole run, which is what a finished run reports: its pools come from committed
     * evidence, so there is no "current" stage to name.
     *
     * <p>The scope field exists because without it these numbers move backwards. A two-stage rule reports
     * {@code 4/4} at the end of the first stage and {@code 0/12} at the start of the second, so a progress
     * bar built on {@code pools / totalPools} goes from complete to zero while the run has only gained
     * progress. The counters were not wrong; the word they belong to was missing.
     */
    public static final class Progress {
        private final String stageId;
        private final int pools;
        private final int totalPools;
        private final long rows;

        /**
         * @param stageId    stage these counters describe, or {@code null} for the run as a whole
         * @param pools      pools completed in that scope
         * @param totalPools pools in that scope, known before the stage starts so a denominator always exists
         * @param rows       rows written so far in that scope
         */
        public Progress(String stageId, int pools, int totalPools, long rows) {
            this.stageId = stageId;
            this.pools = pools;
            this.totalPools = totalPools;
            this.rows = rows;
        }

        public String stageId() {
            return stageId;
        }

        public int pools() {
            return pools;
        }

        public int totalPools() {
            return totalPools;
        }

        public long rows() {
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
            Progress other = (Progress) object;
            return Objects.equals(stageId, other.stageId)
                    && pools == other.pools
                    && totalPools == other.totalPools
                    && rows == other.rows;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stageId);
            hash = 31 * hash + Integer.hashCode(pools);
            hash = 31 * hash + Integer.hashCode(totalPools);
            hash = 31 * hash + Long.hashCode(rows);
            return hash;
        }

        @Override
        public String toString() {
            return "Progress[stageId=" + stageId
                    + ", pools=" + pools
                    + ", totalPools=" + totalPools
                    + ", rows=" + rows + ']';
        }

    }
}
