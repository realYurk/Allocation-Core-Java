package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.exec.RunSink;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The answer to "what would this rule do with these rows", with enough evidence to defend it.
 */
public final class Preview {
    private final List<AllocatedLine> lines;
    private final Conservation conservation;
    private final List<RunSink.Warning> warnings;

    /**
     * @param lines        one entry per terminal coordinates
     * @param conservation input against output for the whole preview
     * @param warnings     non-fatal observations carried through from the engine
     */
    public Preview(List<AllocatedLine> lines, Conservation conservation, List<RunSink.Warning> warnings) {
        lines = ImmutableCollections.listCopy(lines);
        warnings = ImmutableCollections.listCopy(warnings);
        this.lines = lines;
        this.conservation = conservation;
        this.warnings = warnings;
    }

    public List<AllocatedLine> lines() {
        return lines;
    }

    public Conservation conservation() {
        return conservation;
    }

    public List<RunSink.Warning> warnings() {
        return warnings;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        Preview other = (Preview) object;
        return Objects.equals(lines, other.lines)
                && Objects.equals(conservation, other.conservation)
                && Objects.equals(warnings, other.warnings);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(lines);
        hash = 31 * hash + Objects.hashCode(conservation);
        hash = 31 * hash + Objects.hashCode(warnings);
        return hash;
    }

    @Override
    public String toString() {
        return "Preview[lines=" + lines
                + ", conservation=" + conservation
                + ", warnings=" + warnings + ']';
    }

    /** One allocated coordinate and the decision that produced it. */
    public static final class AllocatedLine {
        private final Map<String, String> coord;
        private final Money amount;
        private final ShareTrace trace;

        public AllocatedLine(Map<String, String> coord, Money amount, ShareTrace trace) {
            coord = ImmutableCollections.mapCopy(coord);
            this.coord = coord;
            this.amount = amount;
            this.trace = trace;
        }

        public Map<String, String> coord() {
            return coord;
        }

        public Money amount() {
            return amount;
        }

        public ShareTrace trace() {
            return trace;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            AllocatedLine other = (AllocatedLine) object;
            return Objects.equals(coord, other.coord)
                    && Objects.equals(amount, other.amount)
                    && Objects.equals(trace, other.trace);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(coord);
            hash = 31 * hash + Objects.hashCode(amount);
            hash = 31 * hash + Objects.hashCode(trace);
            return hash;
        }

        @Override
        public String toString() {
            return "AllocatedLine[coord=" + coord
                    + ", amount=" + amount
                    + ", trace=" + trace + ']';
        }

    }

    /**
     * Why this coordinate received this amount.
     *
     * <p>{@code weight} and {@code denominator} are driver units, scaled by 10<sup>6</sup>, the same
     * scale the rule uses for shares. They are reported raw rather than as a percentage so the numbers
     * can be checked against the source file without rounding, which is the point of an explanation.
     */
    public static final class ShareTrace {
        private final Money poolAmount;
        private final long weight;
        private final long denominator;
        private final int remainderRank;
        private final boolean gotResidual;

        /**
         * @param poolAmount    the pool the coordinate was allocated from
         * @param weight        driver weight for this target, scaled by 10<sup>6</sup>
         * @param denominator   sum of driver weights in the pool, scaled by 10<sup>6</sup>
         * @param remainderRank position in the settlement order, {@code 0} first in line and {@code -1} unknown
         * @param gotResidual   whether the amount includes a residual unit
         */
        public ShareTrace(
                Money poolAmount,
                long weight,
                long denominator,
                int remainderRank,
                boolean gotResidual) {
            this.poolAmount = poolAmount;
            this.weight = weight;
            this.denominator = denominator;
            this.remainderRank = remainderRank;
            this.gotResidual = gotResidual;
        }

        public Money poolAmount() {
            return poolAmount;
        }

        public long weight() {
            return weight;
        }

        public long denominator() {
            return denominator;
        }

        public int remainderRank() {
            return remainderRank;
        }

        public boolean gotResidual() {
            return gotResidual;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ShareTrace other = (ShareTrace) object;
            return Objects.equals(poolAmount, other.poolAmount)
                    && weight == other.weight
                    && denominator == other.denominator
                    && remainderRank == other.remainderRank
                    && gotResidual == other.gotResidual;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(poolAmount);
            hash = 31 * hash + Long.hashCode(weight);
            hash = 31 * hash + Long.hashCode(denominator);
            hash = 31 * hash + Integer.hashCode(remainderRank);
            hash = 31 * hash + Boolean.hashCode(gotResidual);
            return hash;
        }

        @Override
        public String toString() {
            return "ShareTrace[poolAmount=" + poolAmount
                    + ", weight=" + weight
                    + ", denominator=" + denominator
                    + ", remainderRank=" + remainderRank
                    + ", gotResidual=" + gotResidual + ']';
        }

    }

    /** Whole-preview balance check. */
    public static final class Conservation {
        private final Money input;
        private final Money output;
        private final boolean balanced;

        public Conservation(Money input, Money output, boolean balanced) {
            this.input = input;
            this.output = output;
            this.balanced = balanced;
        }

        public Money input() {
            return input;
        }

        public Money output() {
            return output;
        }

        public boolean balanced() {
            return balanced;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Conservation other = (Conservation) object;
            return Objects.equals(input, other.input)
                    && Objects.equals(output, other.output)
                    && balanced == other.balanced;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(input);
            hash = 31 * hash + Objects.hashCode(output);
            hash = 31 * hash + Boolean.hashCode(balanced);
            return hash;
        }

        @Override
        public String toString() {
            return "Conservation[input=" + input
                    + ", output=" + output
                    + ", balanced=" + balanced + ']';
        }

    }
}
