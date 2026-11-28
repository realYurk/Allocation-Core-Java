package io.allocation.kernel.exec;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;

/** Request-local counters used only by the sequential preview executor. */
final class PreviewBudget {
    private final PreviewLimits limits;
    private long amountRows;
    private long driverRows;
    private long routedRows;
    private long stageRows;
    private long driverEvaluations;

    PreviewBudget(PreviewLimits limits) {
        this.limits = limits;
    }

    void amountRow() {
        check(++amountRows, limits.maxAmountRows(), "amount rows");
    }

    void driverRow() {
        check(++driverRows, limits.maxDriverRows(), "driver rows");
    }

    void routedRow() {
        check(++routedRows, limits.maxGeneratedRows(), "routed rows");
    }

    void outputRow() {
        check(++stageRows, limits.maxGeneratedRows(), "stage output rows");
    }

    void checkPendingOutputs(long pending) {
        check(stageRows + pending, limits.maxGeneratedRows(), "stage output rows");
    }

    void evaluateDrivers(int rows) {
        driverEvaluations += rows;
        check(driverEvaluations, limits.maxDriverEvaluations(), "driver evaluations");
    }

    private static void check(long rows, int maximum, String measure) {
        if (rows > maximum) {
            throw new AllocationException(ErrorCode.REQUEST_TOO_LARGE,
                    "preview exceeds the " + measure + " limit of " + maximum
                            + ". Reduce the preview input or submit an asynchronous run");
        }
    }
}
