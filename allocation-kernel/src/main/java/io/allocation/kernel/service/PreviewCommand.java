package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.exec.AllocationInput;
import io.allocation.kernel.exec.PreviewLimits;
import io.allocation.kernel.text.Text;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A preview request.
 */
public final class PreviewCommand {
    private final String ruleCode;
    private final List<AmountRow> rows;
    private final boolean explain;
    private final AllocationInput input;

    /**
     * @param ruleCode rule to execute
     * @param rows     amount rows, already scaled, with drivers loaded from the rule directory
     * @param explain  whether to include the per-coordinate decision trace
     * @param input    optional host-supplied amounts and drivers, used with an empty {@code rows} list
     */
    public PreviewCommand(String ruleCode, List<AmountRow> rows, boolean explain, AllocationInput input) {
        if (ruleCode == null || Text.isJavaBlank(ruleCode)) {
            throw new IllegalArgumentException("ruleCode is required");
        }
        rows = ImmutableCollections.listCopy(rows);
        if (input != null && !rows.isEmpty()) {
            throw new IllegalArgumentException("preview accepts either rows or a custom input");
        }
        this.ruleCode = ruleCode;
        this.rows = rows;
        this.explain = explain;
        this.input = input;
    }

    public String ruleCode() {
        return ruleCode;
    }

    public List<AmountRow> rows() {
        return rows;
    }

    public boolean explain() {
        return explain;
    }

    public AllocationInput input() {
        return input;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        PreviewCommand other = (PreviewCommand) object;
        return Objects.equals(ruleCode, other.ruleCode)
                && Objects.equals(rows, other.rows)
                && explain == other.explain
                && Objects.equals(input, other.input);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(ruleCode);
        hash = 31 * hash + Objects.hashCode(rows);
        hash = 31 * hash + Boolean.hashCode(explain);
        hash = 31 * hash + Objects.hashCode(input);
        return hash;
    }

    @Override
    public String toString() {
        return "PreviewCommand[ruleCode=" + ruleCode
                + ", rows=" + rows
                + ", explain=" + explain
                + ", input=" + input + ']';
    }

    /** Default maximum input rows for synchronous previews. */
    public static final int MAX_ROWS = PreviewLimits.DEFAULT_MAX_AMOUNT_ROWS;

    public PreviewCommand(String ruleCode, List<AmountRow> rows, boolean explain) {
        this(ruleCode, rows, explain, null);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Fluent construction. */
    public static final class Builder {
        private String ruleCode;
        private List<AmountRow> rows = Collections.emptyList();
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
