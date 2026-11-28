package io.allocation.kernel.service;

import io.allocation.kernel.exec.AllocationInput;
import io.allocation.kernel.exec.PreviewLimits;

import java.util.List;

/**
 * A preview request.
 *
 * @param ruleCode rule to execute
 * @param rows     amount rows, already scaled, with drivers loaded from the rule directory
 * @param explain  whether to include the per-coordinate decision trace
 * @param input    optional host-supplied amounts and drivers, used with an empty {@code rows} list
 */
public record PreviewCommand(String ruleCode, List<AmountRow> rows, boolean explain, AllocationInput input) {

    /** Default maximum input rows for synchronous previews. */
    public static final int MAX_ROWS = PreviewLimits.DEFAULT_MAX_AMOUNT_ROWS;

    public PreviewCommand {
        if (ruleCode == null || ruleCode.isBlank()) {
            throw new IllegalArgumentException("ruleCode is required");
        }
        rows = List.copyOf(rows);
        if (input != null && !rows.isEmpty()) {
            throw new IllegalArgumentException("preview accepts either rows or a custom input");
        }
    }

    public PreviewCommand(String ruleCode, List<AmountRow> rows, boolean explain) {
        this(ruleCode, rows, explain, null);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Fluent construction. */
    public static final class Builder {
        private String ruleCode;
        private List<AmountRow> rows = List.of();
        private boolean explain;
        private AllocationInput input;

        public Builder ruleCode(String value) {
            this.ruleCode = value;
            return this;
        }

        public Builder rows(List<AmountRow> value) {
            this.rows = value;
            return this;
        }

        public Builder explain(boolean value) {
            this.explain = value;
            return this;
        }

        /** Uses the host input for all amount and driver datasets declared by the rule. */
        public Builder input(AllocationInput value) {
            this.input = value;
            return this;
        }

        public PreviewCommand build() {
            return new PreviewCommand(ruleCode, rows, explain, input);
        }
    }
}
