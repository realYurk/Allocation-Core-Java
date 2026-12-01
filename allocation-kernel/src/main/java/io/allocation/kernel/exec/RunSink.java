package io.allocation.kernel.exec;

import io.allocation.kernel.coord.Coord;

import java.util.Objects;

/**
 * Receives every artefact a run produces.
 *
 * <p>Defining the sink as callbacks rather than a set of files is what lets the same engine serve a CSV
 * batch, a database-backed service, and a test that wants to assert on the ledger directly. The
 * directory implementation and the in-memory implementation therefore exercise exactly the same code
 * path — there is no "production mode" that is only ever tested in production.
 *
 * <p>Ordering guarantee: all callbacks arrive in a single thread, in deterministic order (stage order,
 * then pool key ascending). Implementations need no synchronisation.
 */
public interface RunSink {

    /** One terminal output row. */
    final class ResultLine {
        private final String stage;
        private final String rowId;
        private final Coord coord;
        private final long amount;

        public ResultLine(String stage, String rowId, Coord coord, long amount) {
            this.stage = stage;
            this.rowId = rowId;
            this.coord = coord;
            this.amount = amount;
        }

        public String stage() {
            return stage;
        }

        public String rowId() {
            return rowId;
        }

        public Coord coord() {
            return coord;
        }

        public long amount() {
            return amount;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ResultLine other = (ResultLine) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(rowId, other.rowId)
                    && Objects.equals(coord, other.coord)
                    && amount == other.amount;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(rowId);
            hash = 31 * hash + Objects.hashCode(coord);
            hash = 31 * hash + Long.hashCode(amount);
            return hash;
        }

        @Override
        public String toString() {
            return "ResultLine[stage=" + stage
                    + ", rowId=" + rowId
                    + ", coord=" + coord
                    + ", amount=" + amount + ']';
        }

    }

    /** One allocation decision: how much of a pool went to one target, and why. */
    final class LedgerLine {
        private final String stage;
        private final String rule;
        private final String pool;
        private final String target;
        private final String targetRowId;
        private final long poolAmount;
        private final long shareAmount;
        private final long driverWeight;
        private final long driverDenominator;
        private final long allocatedAmount;
        private final int settlementOrder;

        public LedgerLine(
                String stage,
                String rule,
                String pool,
                String target,
                String targetRowId,
                long poolAmount,
                long shareAmount,
                long driverWeight,
                long driverDenominator,
                long allocatedAmount,
                int settlementOrder) {
            this.stage = stage;
            this.rule = rule;
            this.pool = pool;
            this.target = target;
            this.targetRowId = targetRowId;
            this.poolAmount = poolAmount;
            this.shareAmount = shareAmount;
            this.driverWeight = driverWeight;
            this.driverDenominator = driverDenominator;
            this.allocatedAmount = allocatedAmount;
            this.settlementOrder = settlementOrder;
        }

        public String stage() {
            return stage;
        }

        public String rule() {
            return rule;
        }

        public String pool() {
            return pool;
        }

        public String target() {
            return target;
        }

        public String targetRowId() {
            return targetRowId;
        }

        public long poolAmount() {
            return poolAmount;
        }

        public long shareAmount() {
            return shareAmount;
        }

        public long driverWeight() {
            return driverWeight;
        }

        public long driverDenominator() {
            return driverDenominator;
        }

        public long allocatedAmount() {
            return allocatedAmount;
        }

        public int settlementOrder() {
            return settlementOrder;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            LedgerLine other = (LedgerLine) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(rule, other.rule)
                    && Objects.equals(pool, other.pool)
                    && Objects.equals(target, other.target)
                    && Objects.equals(targetRowId, other.targetRowId)
                    && poolAmount == other.poolAmount
                    && shareAmount == other.shareAmount
                    && driverWeight == other.driverWeight
                    && driverDenominator == other.driverDenominator
                    && allocatedAmount == other.allocatedAmount
                    && settlementOrder == other.settlementOrder;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(rule);
            hash = 31 * hash + Objects.hashCode(pool);
            hash = 31 * hash + Objects.hashCode(target);
            hash = 31 * hash + Objects.hashCode(targetRowId);
            hash = 31 * hash + Long.hashCode(poolAmount);
            hash = 31 * hash + Long.hashCode(shareAmount);
            hash = 31 * hash + Long.hashCode(driverWeight);
            hash = 31 * hash + Long.hashCode(driverDenominator);
            hash = 31 * hash + Long.hashCode(allocatedAmount);
            hash = 31 * hash + Integer.hashCode(settlementOrder);
            return hash;
        }

        @Override
        public String toString() {
            return "LedgerLine[stage=" + stage
                    + ", rule=" + rule
                    + ", pool=" + pool
                    + ", target=" + target
                    + ", targetRowId=" + targetRowId
                    + ", poolAmount=" + poolAmount
                    + ", shareAmount=" + shareAmount
                    + ", driverWeight=" + driverWeight
                    + ", driverDenominator=" + driverDenominator
                    + ", allocatedAmount=" + allocatedAmount
                    + ", settlementOrder=" + settlementOrder + ']';
        }

        /** Creates a historical ledger line for which the complete settlement order is unavailable. */
        public LedgerLine(String stage, String rule, String pool, String target, String targetRowId,
                          long poolAmount, long shareAmount, long driverWeight, long driverDenominator,
                          long allocatedAmount) {
            this(stage, rule, pool, target, targetRowId, poolAmount, shareAmount, driverWeight, driverDenominator,
                    allocatedAmount, 0);
        }
    }

    /** One source row entering a pool, before allocation. */
    final class MembershipLine {
        private final String stage;
        private final String pool;
        private final String upstreamRowId;
        private final long inputAmount;

        public MembershipLine(String stage, String pool, String upstreamRowId, long inputAmount) {
            this.stage = stage;
            this.pool = pool;
            this.upstreamRowId = upstreamRowId;
            this.inputAmount = inputAmount;
        }

        public String stage() {
            return stage;
        }

        public String pool() {
            return pool;
        }

        public String upstreamRowId() {
            return upstreamRowId;
        }

        public long inputAmount() {
            return inputAmount;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            MembershipLine other = (MembershipLine) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(pool, other.pool)
                    && Objects.equals(upstreamRowId, other.upstreamRowId)
                    && inputAmount == other.inputAmount;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(pool);
            hash = 31 * hash + Objects.hashCode(upstreamRowId);
            hash = 31 * hash + Long.hashCode(inputAmount);
            return hash;
        }

        @Override
        public String toString() {
            return "MembershipLine[stage=" + stage
                    + ", pool=" + pool
                    + ", upstreamRowId=" + upstreamRowId
                    + ", inputAmount=" + inputAmount + ']';
        }

    }

    /** Pool-level conservation evidence. */
    final class ReconciliationLine {
        private final String stage;
        private final String pool;
        private final long inputAmount;
        private final long outputAmount;
        private final long delta;
        private final String status;

        public ReconciliationLine(
                String stage,
                String pool,
                long inputAmount,
                long outputAmount,
                long delta,
                String status) {
            this.stage = stage;
            this.pool = pool;
            this.inputAmount = inputAmount;
            this.outputAmount = outputAmount;
            this.delta = delta;
            this.status = status;
        }

        public String stage() {
            return stage;
        }

        public String pool() {
            return pool;
        }

        public long inputAmount() {
            return inputAmount;
        }

        public long outputAmount() {
            return outputAmount;
        }

        public long delta() {
            return delta;
        }

        public String status() {
            return status;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            ReconciliationLine other = (ReconciliationLine) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(pool, other.pool)
                    && inputAmount == other.inputAmount
                    && outputAmount == other.outputAmount
                    && delta == other.delta
                    && Objects.equals(status, other.status);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(pool);
            hash = 31 * hash + Long.hashCode(inputAmount);
            hash = 31 * hash + Long.hashCode(outputAmount);
            hash = 31 * hash + Long.hashCode(delta);
            hash = 31 * hash + Objects.hashCode(status);
            return hash;
        }

        @Override
        public String toString() {
            return "ReconciliationLine[stage=" + stage
                    + ", pool=" + pool
                    + ", inputAmount=" + inputAmount
                    + ", outputAmount=" + outputAmount
                    + ", delta=" + delta
                    + ", status=" + status + ']';
        }

    }

    /** One lineage edge: which upstream row became which downstream row. */
    final class LineageLine {
        private final String stage;
        private final String event;
        private final String parentRowId;
        private final String childRowId;
        private final long parentAmount;

        public LineageLine(
                String stage,
                String event,
                String parentRowId,
                String childRowId,
                long parentAmount) {
            this.stage = stage;
            this.event = event;
            this.parentRowId = parentRowId;
            this.childRowId = childRowId;
            this.parentAmount = parentAmount;
        }

        public String stage() {
            return stage;
        }

        public String event() {
            return event;
        }

        public String parentRowId() {
            return parentRowId;
        }

        public String childRowId() {
            return childRowId;
        }

        public long parentAmount() {
            return parentAmount;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            LineageLine other = (LineageLine) object;
            return Objects.equals(stage, other.stage)
                    && Objects.equals(event, other.event)
                    && Objects.equals(parentRowId, other.parentRowId)
                    && Objects.equals(childRowId, other.childRowId)
                    && parentAmount == other.parentAmount;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Objects.hashCode(event);
            hash = 31 * hash + Objects.hashCode(parentRowId);
            hash = 31 * hash + Objects.hashCode(childRowId);
            hash = 31 * hash + Long.hashCode(parentAmount);
            return hash;
        }

        @Override
        public String toString() {
            return "LineageLine[stage=" + stage
                    + ", event=" + event
                    + ", parentRowId=" + parentRowId
                    + ", childRowId=" + childRowId
                    + ", parentAmount=" + parentAmount + ']';
        }

    }

    /**
     * A non-fatal observation.
     */
    final class Warning {
        private final String code;
        private final String message;
        private final String stageId;
        private final String allocationId;

        /**
         * @param code machine-readable identifier, for example {@code W_TARGET_MISSING_DRIVER}
         */
        public Warning(String code, String message, String stageId, String allocationId) {
            this.code = code;
            this.message = message;
            this.stageId = stageId;
            this.allocationId = allocationId;
        }

        public String code() {
            return code;
        }

        public String message() {
            return message;
        }

        public String stageId() {
            return stageId;
        }

        public String allocationId() {
            return allocationId;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Warning other = (Warning) object;
            return Objects.equals(code, other.code)
                    && Objects.equals(message, other.message)
                    && Objects.equals(stageId, other.stageId)
                    && Objects.equals(allocationId, other.allocationId);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(code);
            hash = 31 * hash + Objects.hashCode(message);
            hash = 31 * hash + Objects.hashCode(stageId);
            hash = 31 * hash + Objects.hashCode(allocationId);
            return hash;
        }

        @Override
        public String toString() {
            return "Warning[code=" + code
                    + ", message=" + message
                    + ", stageId=" + stageId
                    + ", allocationId=" + allocationId + ']';
        }

    }

    void result(ResultLine line);

    void ledger(LedgerLine line);

    /** Whether the sink needs the full candidate ranking on ledger lines. */
    default boolean wantsSettlementOrder() {
        return false;
    }

    void membership(MembershipLine line);

    void reconciliation(ReconciliationLine line);

    void lineage(LineageLine line);

    /** Non-fatal observations. The default ignores them. */
    default void warning(Warning warning) {
    }
}
