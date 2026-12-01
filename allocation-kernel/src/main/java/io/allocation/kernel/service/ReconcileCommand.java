package io.allocation.kernel.service;

import io.allocation.kernel.reconcile.Reconciler;
import io.allocation.kernel.text.Text;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A reconciliation request against a published run.
 */
public final class ReconcileCommand {
    private final String runId;
    private final Path reference;
    private final String tolerance;
    private final Reconciler.DuplicatePolicy duplicates;

    /**
     * @param runId      run whose results are compared
     * @param reference  the independent answer, in the same coordinate shape
     * @param tolerance  absolute tolerance as a decimal literal, scaled by the rule precision
     * @param duplicates what to do when the reference repeats a coordinate
     */
    public ReconcileCommand(
            String runId,
            Path reference,
            String tolerance,
            Reconciler.DuplicatePolicy duplicates) {
        if (runId == null || Text.isJavaBlank(runId)) {
            throw new IllegalArgumentException("runId is required");
        }
        if (reference == null) {
            throw new IllegalArgumentException("reference is required");
        }
        tolerance = tolerance == null || Text.isJavaBlank(tolerance) ? "0" : tolerance;
        duplicates = duplicates == null ? Reconciler.DuplicatePolicy.AGGREGATE : duplicates;
        this.runId = runId;
        this.reference = reference;
        this.tolerance = tolerance;
        this.duplicates = duplicates;
    }

    public String runId() {
        return runId;
    }

    public Path reference() {
        return reference;
    }

    public String tolerance() {
        return tolerance;
    }

    public Reconciler.DuplicatePolicy duplicates() {
        return duplicates;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        ReconcileCommand other = (ReconcileCommand) object;
        return Objects.equals(runId, other.runId)
                && Objects.equals(reference, other.reference)
                && Objects.equals(tolerance, other.tolerance)
                && Objects.equals(duplicates, other.duplicates);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(runId);
        hash = 31 * hash + Objects.hashCode(reference);
        hash = 31 * hash + Objects.hashCode(tolerance);
        hash = 31 * hash + Objects.hashCode(duplicates);
        return hash;
    }

    @Override
    public String toString() {
        return "ReconcileCommand[runId=" + runId
                + ", reference=" + reference
                + ", tolerance=" + tolerance
                + ", duplicates=" + duplicates + ']';
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Fluent construction. */
    public static final class Builder {
        private String runId;
        private Path reference;
        private String tolerance = "0";
        private Reconciler.DuplicatePolicy duplicates = Reconciler.DuplicatePolicy.AGGREGATE;

        public Builder runId(String value) {
            this.runId = value;
            return this;
        }

        public Builder reference(Path value) {
            this.reference = value;
            return this;
        }

        public Builder tolerance(String value) {
            this.tolerance = value;
            return this;
        }

        public Builder duplicatePolicy(Reconciler.DuplicatePolicy value) {
            this.duplicates = value;
            return this;
        }

        public ReconcileCommand build() {
            return new ReconcileCommand(runId, reference, tolerance, duplicates);
        }
    }
}
