package io.allocation.kernel.exec;

/**
 * Host-side limits for synchronous previews.
 */
public final class PreviewLimits {
    private final int maxAmountRows;
    private final int maxDriverRows;
    private final int maxGeneratedRows;
    private final int maxDriverEvaluations;
    private final int maxConcurrent;

    /**
     * @param maxAmountRows        source rows across all amount datasets
     * @param maxDriverRows        rows loaded across all distinct driver dataset and weight-field pairs
     * @param maxGeneratedRows     upper bound applied to routed rows and, independently, to stage output rows
     * @param maxDriverEvaluations driver rows considered during rule indexing and pool evaluation
     * @param maxConcurrent        simultaneous previews on a service instance
     */
    public PreviewLimits(
            int maxAmountRows,
            int maxDriverRows,
            int maxGeneratedRows,
            int maxDriverEvaluations,
            int maxConcurrent) {
        if (maxAmountRows < 1 || maxDriverRows < 1 || maxGeneratedRows < 1
                || maxDriverEvaluations < 1 || maxConcurrent < 1) {
            throw new IllegalArgumentException("preview limits must be positive");
        }
        this.maxAmountRows = maxAmountRows;
        this.maxDriverRows = maxDriverRows;
        this.maxGeneratedRows = maxGeneratedRows;
        this.maxDriverEvaluations = maxDriverEvaluations;
        this.maxConcurrent = maxConcurrent;
    }

    public int maxAmountRows() {
        return maxAmountRows;
    }

    public int maxDriverRows() {
        return maxDriverRows;
    }

    public int maxGeneratedRows() {
        return maxGeneratedRows;
    }

    public int maxDriverEvaluations() {
        return maxDriverEvaluations;
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        PreviewLimits other = (PreviewLimits) object;
        return maxAmountRows == other.maxAmountRows
                && maxDriverRows == other.maxDriverRows
                && maxGeneratedRows == other.maxGeneratedRows
                && maxDriverEvaluations == other.maxDriverEvaluations
                && maxConcurrent == other.maxConcurrent;
    }

    @Override
    public int hashCode() {
        int hash = Integer.hashCode(maxAmountRows);
        hash = 31 * hash + Integer.hashCode(maxDriverRows);
        hash = 31 * hash + Integer.hashCode(maxGeneratedRows);
        hash = 31 * hash + Integer.hashCode(maxDriverEvaluations);
        hash = 31 * hash + Integer.hashCode(maxConcurrent);
        return hash;
    }

    @Override
    public String toString() {
        return "PreviewLimits[maxAmountRows=" + maxAmountRows
                + ", maxDriverRows=" + maxDriverRows
                + ", maxGeneratedRows=" + maxGeneratedRows
                + ", maxDriverEvaluations=" + maxDriverEvaluations
                + ", maxConcurrent=" + maxConcurrent + ']';
    }

    public static final int DEFAULT_MAX_AMOUNT_ROWS = 100_000;
    private static final PreviewLimits DEFAULTS =
            new PreviewLimits(DEFAULT_MAX_AMOUNT_ROWS, 100_000, 250_000, 1_000_000, 2);

    public static PreviewLimits defaults() {
        return DEFAULTS;
    }
}
