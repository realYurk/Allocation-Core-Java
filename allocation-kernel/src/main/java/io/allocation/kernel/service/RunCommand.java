package io.allocation.kernel.service;

import io.allocation.kernel.exec.Executor;
import io.allocation.kernel.text.Text;

import java.util.Objects;

/**
 * A full-run request.
 */
public final class RunCommand {
    private final String ruleCode;
    private final AmountSource source;
    private final String idempotencyKey;
    private final Options options;

    /**
     * @param ruleCode       rule to execute
     * @param source         where the amounts come from
     * @param idempotencyKey optional; the same key, rule, input and result policy replay the original run
     * @param options        execution and retention settings
     */
    public RunCommand(String ruleCode, AmountSource source, String idempotencyKey, Options options) {
        if (ruleCode == null || Text.isJavaBlank(ruleCode)) {
            throw new IllegalArgumentException("ruleCode is required");
        }
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
        options = options == null ? Options.defaults() : options;
        this.ruleCode = ruleCode;
        this.source = source;
        this.idempotencyKey = idempotencyKey;
        this.options = options;
    }

    public String ruleCode() {
        return ruleCode;
    }

    public AmountSource source() {
        return source;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public Options options() {
        return options;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        RunCommand other = (RunCommand) object;
        return Objects.equals(ruleCode, other.ruleCode)
                && Objects.equals(source, other.source)
                && Objects.equals(idempotencyKey, other.idempotencyKey)
                && Objects.equals(options, other.options);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(ruleCode);
        hash = 31 * hash + Objects.hashCode(source);
        hash = 31 * hash + Objects.hashCode(idempotencyKey);
        hash = 31 * hash + Objects.hashCode(options);
        return hash;
    }

    @Override
    public String toString() {
        return "RunCommand[ruleCode=" + ruleCode
                + ", source=" + source
                + ", idempotencyKey=" + idempotencyKey
                + ", options=" + options + ']';
    }

    /**
     * Execution settings.
     */
    public static final class Options {
        private final int workers;
        private final boolean retainResultLines;
        private final boolean failOnMissingTarget;
        private final long maxRowsInMemory;

        /**
         * @param workers            pool-level parallelism; output is identical for any value
         * @param retainResultLines  whether to keep terminal lines for {@code result}/{@code explain}
         * @param failOnMissingTarget whether a declared target without a driver weight blocks the run
         */
        public Options(
                int workers,
                boolean retainResultLines,
                boolean failOnMissingTarget,
                long maxRowsInMemory) {
            if (workers < 1) {
                throw new IllegalArgumentException("workers must be at least 1");
            }
            if (maxRowsInMemory < 1) {
                throw new IllegalArgumentException("maxRowsInMemory must be at least 1");
            }
            this.workers = workers;
            this.retainResultLines = retainResultLines;
            this.failOnMissingTarget = failOnMissingTarget;
            this.maxRowsInMemory = maxRowsInMemory;
        }

        public int workers() {
            return workers;
        }

        public boolean retainResultLines() {
            return retainResultLines;
        }

        public boolean failOnMissingTarget() {
            return failOnMissingTarget;
        }

        public long maxRowsInMemory() {
            return maxRowsInMemory;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Options other = (Options) object;
            return workers == other.workers
                    && retainResultLines == other.retainResultLines
                    && failOnMissingTarget == other.failOnMissingTarget
                    && maxRowsInMemory == other.maxRowsInMemory;
        }

        @Override
        public int hashCode() {
            int hash = Integer.hashCode(workers);
            hash = 31 * hash + Boolean.hashCode(retainResultLines);
            hash = 31 * hash + Boolean.hashCode(failOnMissingTarget);
            hash = 31 * hash + Long.hashCode(maxRowsInMemory);
            return hash;
        }

        @Override
        public String toString() {
            return "Options[workers=" + workers
                    + ", retainResultLines=" + retainResultLines
                    + ", failOnMissingTarget=" + failOnMissingTarget
                    + ", maxRowsInMemory=" + maxRowsInMemory + ']';
        }

        /** Options with the engine's default spill budget. */
        public Options(int workers, boolean retainResultLines, boolean failOnMissingTarget) {
            this(workers, retainResultLines, failOnMissingTarget,
                    Executor.Options.DEFAULT_MAX_ROWS_IN_MEMORY);
        }

        public static Options defaults() {
            return new Options(1, true, false);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Fluent construction. */
    public static final class Builder {
        private String ruleCode;
        private AmountSource source;
        private String idempotencyKey;
        private Options options = Options.defaults();

        public Builder ruleCode(String value) {
            this.ruleCode = value;
            return this;
        }

        public Builder source(AmountSource value) {
            this.source = value;
            return this;
        }

        public Builder idempotencyKey(String value) {
            this.idempotencyKey = value;
            return this;
        }

        public Builder options(Options value) {
            this.options = value;
            return this;
        }

        public RunCommand build() {
            return new RunCommand(ruleCode, source, idempotencyKey, options);
        }
    }
}
