package io.allocation.kernel.exec;

/**
 * Host-side limits for synchronous previews.
 *
 * @param maxAmountRows        source rows across all amount datasets
 * @param maxDriverRows        rows loaded across all distinct driver dataset and weight-field pairs
 * @param maxGeneratedRows     upper bound applied to routed rows and, independently, to stage output rows
 * @param maxDriverEvaluations driver rows considered during rule indexing and pool evaluation
 * @param maxConcurrent        simultaneous previews on a service instance
 */
public record PreviewLimits(int maxAmountRows, int maxDriverRows, int maxGeneratedRows,
                            int maxDriverEvaluations, int maxConcurrent) {

    public static final int DEFAULT_MAX_AMOUNT_ROWS = 100_000;
    private static final PreviewLimits DEFAULTS =
            new PreviewLimits(DEFAULT_MAX_AMOUNT_ROWS, 100_000, 250_000, 1_000_000, 2);

    public PreviewLimits {
        if (maxAmountRows < 1 || maxDriverRows < 1 || maxGeneratedRows < 1
                || maxDriverEvaluations < 1 || maxConcurrent < 1) {
            throw new IllegalArgumentException("preview limits must be positive");
        }
    }

    public static PreviewLimits defaults() {
        return DEFAULTS;
    }
}
