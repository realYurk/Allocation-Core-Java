package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The complete decision chain for one coordinate.
 *
 * <p>"Explain" is not a summary. It answers the question a controller actually asks — why did this
 * partner receive 370.37 and not 370.38 — with the pool it came from, the weight, the denominator, its
 * position in the settlement order, and the rule digest that was in force.
 */
public final class Explain {
    private final String runId;
    private final Map<String, String> coord;
    private final String ruleSha256;
    private final List<Step> steps;

    /**
     * @param ruleSha256 digest of the rule document the run executed
     */
    public Explain(String runId, Map<String, String> coord, String ruleSha256, List<Step> steps) {
        coord = ImmutableCollections.mapCopy(coord);
        steps = ImmutableCollections.listCopy(steps);
        this.runId = runId;
        this.coord = coord;
        this.ruleSha256 = ruleSha256;
        this.steps = steps;
    }

    public String runId() {
        return runId;
    }

    public Map<String, String> coord() {
        return coord;
    }

    public String ruleSha256() {
        return ruleSha256;
    }

    public List<Step> steps() {
        return steps;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        Explain other = (Explain) object;
        return Objects.equals(runId, other.runId)
                && Objects.equals(coord, other.coord)
                && Objects.equals(ruleSha256, other.ruleSha256)
                && Objects.equals(steps, other.steps);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(runId);
        hash = 31 * hash + Objects.hashCode(coord);
        hash = 31 * hash + Objects.hashCode(ruleSha256);
        hash = 31 * hash + Objects.hashCode(steps);
        return hash;
    }

    @Override
    public String toString() {
        return "Explain[runId=" + runId
                + ", coord=" + coord
                + ", ruleSha256=" + ruleSha256
                + ", steps=" + steps + ']';
    }

    /**
     * One pool's contribution to the coordinate.
     */
    public static final class Step {
        private final String stageId;
        private final String ruleId;
        private final String poolKey;
        private final Money poolAmount;
        private final Money shareAmount;
        private final long weight;
        private final long denominator;
        private final int remainderRank;
        private final boolean gotResidual;
        private final Money allocatedAmount;

        /**
         * @param remainderRank position in the settlement order, {@code 0} first in line and {@code -1} unknown
         * @param gotResidual   whether this amount includes a residual unit
         */
        public Step(
                String stageId,
                String ruleId,
                String poolKey,
                Money poolAmount,
                Money shareAmount,
                long weight,
                long denominator,
                int remainderRank,
                boolean gotResidual,
                Money allocatedAmount) {
            this.stageId = stageId;
            this.ruleId = ruleId;
            this.poolKey = poolKey;
            this.poolAmount = poolAmount;
            this.shareAmount = shareAmount;
            this.weight = weight;
            this.denominator = denominator;
            this.remainderRank = remainderRank;
            this.gotResidual = gotResidual;
            this.allocatedAmount = allocatedAmount;
        }

        public String stageId() {
            return stageId;
        }

        public String ruleId() {
            return ruleId;
        }

        public String poolKey() {
            return poolKey;
        }

        public Money poolAmount() {
            return poolAmount;
        }

        public Money shareAmount() {
            return shareAmount;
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

        public Money allocatedAmount() {
            return allocatedAmount;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Step other = (Step) object;
            return Objects.equals(stageId, other.stageId)
                    && Objects.equals(ruleId, other.ruleId)
                    && Objects.equals(poolKey, other.poolKey)
                    && Objects.equals(poolAmount, other.poolAmount)
                    && Objects.equals(shareAmount, other.shareAmount)
                    && weight == other.weight
                    && denominator == other.denominator
                    && remainderRank == other.remainderRank
                    && gotResidual == other.gotResidual
                    && Objects.equals(allocatedAmount, other.allocatedAmount);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stageId);
            hash = 31 * hash + Objects.hashCode(ruleId);
            hash = 31 * hash + Objects.hashCode(poolKey);
            hash = 31 * hash + Objects.hashCode(poolAmount);
            hash = 31 * hash + Objects.hashCode(shareAmount);
            hash = 31 * hash + Long.hashCode(weight);
            hash = 31 * hash + Long.hashCode(denominator);
            hash = 31 * hash + Integer.hashCode(remainderRank);
            hash = 31 * hash + Boolean.hashCode(gotResidual);
            hash = 31 * hash + Objects.hashCode(allocatedAmount);
            return hash;
        }

        @Override
        public String toString() {
            return "Step[stageId=" + stageId
                    + ", ruleId=" + ruleId
                    + ", poolKey=" + poolKey
                    + ", poolAmount=" + poolAmount
                    + ", shareAmount=" + shareAmount
                    + ", weight=" + weight
                    + ", denominator=" + denominator
                    + ", remainderRank=" + remainderRank
                    + ", gotResidual=" + gotResidual
                    + ", allocatedAmount=" + allocatedAmount + ']';
        }

    }
}
