package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.exec.AllocationInput;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Where the amounts and driver weights come from.
 *
 * <p>Three shapes: a directory the rule's own dataset paths resolve against, rows a caller has already
 * decoded, and an {@link AllocationInput} the host implemented itself. The third is not a convenience —
 * it is the only way a host whose data lives in a database, an object store or a mapper cursor can run a
 * full allocation at all. Until it existed, the "override {@code forEachAmount}" advice in
 * {@code docs/API.md} §6 was a documented promise with no door into the service layer.
 *
 * <p>The second shape is what makes a "preview" identical to a batch run — same executor, same
 * arithmetic, different way of arriving at the rows — which is the whole reason the input is an interface
 * rather than a file reader.
 */
public interface AmountSource {

    /**
     * Datasets read from {@code baseDirectory}, using the relative paths declared in the rule itself.
     */
    final class Csv implements AmountSource {
        private final Path baseDirectory;

        /**
         * @param baseDirectory directory the rule's dataset paths are relative to
         */
        public Csv(Path baseDirectory) {
            if (baseDirectory == null) {
                throw new IllegalArgumentException("baseDirectory is required");
            }
            this.baseDirectory = baseDirectory;
        }

        public Path baseDirectory() {
            return baseDirectory;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Csv other = (Csv) object;
            return Objects.equals(baseDirectory, other.baseDirectory);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(baseDirectory);
        }

        @Override
        public String toString() {
            return "Csv[baseDirectory=" + baseDirectory + ']';
        }

    }

    /** Rows supplied in memory, already decoded by the caller. */
    final class InMemory implements AmountSource {
        private final List<AmountRow> rows;

        public InMemory(List<AmountRow> rows) {
            rows = ImmutableCollections.listCopy(rows);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("in-memory preview needs at least one row");
            }
            this.rows = rows;
        }

        public List<AmountRow> rows() {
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
            InMemory other = (InMemory) object;
            return Objects.equals(rows, other.rows);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(rows);
        }

        @Override
        public String toString() {
            return "InMemory[rows=" + rows + ']';
        }

    }

    /**
     * An input the host implemented: a JDBC cursor, an object-store stream, a mapper iterator.
     *
     * <p>Everything the engine needs from a source is already on {@link AllocationInput}: stream the
     * amounts, stream the drivers, and say what the data was. A host that overrides {@code forEachAmount}
     * and {@code forEachDriver} keeps memory proportional to one row rather than to the table — the
     * difference between a run that needs a big heap and one that does not.
     *
     * <p><b>A fingerprint is not optional here when an idempotency key is used.</b> The key is a promise
     * that "the same key means the same data", and the engine keeps that promise by hashing what it read.
     * An input returning {@code null} from {@link AllocationInput#fingerprint} cannot tell two different
     * tables apart, so the promise would turn a retry after a data change into the previous run's answer —
     * a wrong number that looks like a cache hit. That submission is refused with {@code ALLOC_013}
     * instead of answered. Without a key, a null fingerprint is fine and is recorded as {@code absent} in
     * the run summary.
     */
    final class Custom implements AmountSource {
        private final AllocationInput input;

        public Custom(AllocationInput input) {
            if (input == null) {
                throw new IllegalArgumentException("a custom source needs an AllocationInput");
            }
            this.input = input;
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
            Custom other = (Custom) object;
            return Objects.equals(input, other.input);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(input);
        }

        @Override
        public String toString() {
            return "Custom[input=" + input + ']';
        }

    }
}
