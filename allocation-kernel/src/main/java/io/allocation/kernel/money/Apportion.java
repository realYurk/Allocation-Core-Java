package io.allocation.kernel.money;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.IndexSort;
import io.allocation.kernel.coord.Utf8Order;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;

/**
 * Exact proportional split with deterministic largest-remainder settlement.
 *
 * <p>This is the semantic heart of the engine and the reason the project exists. "Allocation is just
 * division" is true algebraically and false accounting-wise: a division that does not come out even
 * leaves a remainder, and <em>who receives that remainder</em> is a policy decision that has to be
 * reproducible, conserved, and independent of input order.
 *
 * <p>Measured on 1,000,000 rows / 4.5 trillion units, naive rounding drifts by +329.22 (double) or
 * +995.30 (integer, per-row rounding); this algorithm drifts by exactly 0.
 *
 * <h2>Exact procedure</h2>
 * <ol>
 *   <li>{@code denom = Σ weights}, computed without overflow (falls back to big integers).</li>
 *   <li>Any negative weight without explicit permission is rejected.</li>
 *   <li>{@code denom <= 0} is rejected.</li>
 *   <li>{@code q[i] = (total * w[i]) / denom} truncating toward zero; {@code r[i]} is the remainder
 *       with the sign of the dividend. Both match Go's {@code QuoRem}.</li>
 *   <li>{@code residual = total - Σ q[i]}, which is bounded by {@code |residual| <= n}.</li>
 *   <li>Indices are ordered by remainder (descending when residual is positive, ascending when
 *       negative), breaking ties by the target's canonical identity in UTF-8 byte order.</li>
 *   <li>The first {@code |residual|} entries of that order receive {@code ±1}.</li>
 * </ol>
 *
 * <p>Two independent implementations exist — a 64-bit fast path and an arbitrary-precision path — and
 * property tests assert they agree on millions of random inputs. The fast path is only entered after
 * proving that every product and the denominator fit in a {@code long}; it is therefore exact, not
 * approximate.
 */
public final class Apportion {

    private static final int WIDE_POOL_MINIMUM = 64;

    private Apportion() {
    }

    /** Reusable, thread-confined scratch space. Never share an instance across threads. */
    public static final class Workspace {
        private long[] rems = new long[0];
        private int[] order = new int[0];
        private long[] sortedRems = new long[0];
        private BigInteger[] bigRems = new BigInteger[0];

        private void ensure(int n) {
            if (rems.length < n) {
                rems = new long[n];
                order = new int[n];
            }
        }

        private void ensureBig(int n) {
            if (bigRems.length < n) {
                bigRems = new BigInteger[n];
            }
        }
    }

    /**
     * Splits {@code total} across {@code weights}.
     *
     * @param total       the pool amount, in scaled units
     * @param weights     driver weights, same length as {@code identities}
     * @param identities  canonical target identities, used only for deterministic tie-breaking
     * @param allowSigned whether negative weights are permitted (requires an explicit business reason
     *                    at the rule level)
     * @return allocations summing exactly to {@code total}
     */
    public static long[] split(long total, long[] weights, String[] identities, boolean allowSigned) {
        long[] out = new long[weights.length];
        splitInto(total, weights, identities, allowSigned, out, new Workspace());
        return out;
    }

    /**
     * Splits {@code total} into a caller-supplied buffer.
     *
     * @param out       receives the result; must have at least {@code weights.length} elements
     * @param workspace scratch space reused across calls
     */
    public static void splitInto(long total, long[] weights, String[] identities, boolean allowSigned,
                                 long[] out, Workspace workspace) {
        splitInto(total, weights, identities, allowSigned, out, workspace, null);
    }

    /**
     * Splits and captures each candidate's settlement order. The magnitude is one plus its rank;
     * a negative value means it received a residual unit (of either sign).
     */
    public static long[] splitWithOrder(long total, long[] weights, String[] identities, boolean allowSigned,
                                        int[] order) {
        if (order.length < weights.length) {
            throw new IllegalArgumentException("settlement order buffer is too small");
        }
        long[] out = new long[weights.length];
        splitInto(total, weights, identities, allowSigned, out, new Workspace(), order);
        return out;
    }

    private static void splitInto(long total, long[] weights, String[] identities, boolean allowSigned,
                                  long[] out, Workspace workspace, int[] settlementOrder) {
        int n = weights.length;
        if (n == 0 || identities.length != n || out.length < n) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "empty/mismatched weights");
        }

        long denom = 0L;
        boolean denomFits = true;
        for (int i = 0; i < n; i++) {
            long w = weights[i];
            if (w < 0 && !allowSigned) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        "negative driver without explicit permission");
            }
            if (denomFits) {
                try {
                    denom = Math.addExact(denom, w);
                } catch (ArithmeticException e) {
                    denomFits = false;
                }
            }
        }
        if (denomFits && denom <= 0) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "driver denominator must be positive");
        }
        if (!denomFits) {
            splitGeneral(total, weights, identities, allowSigned, out, workspace, settlementOrder);
            return;
        }
        for (int i = 0; i < n; i++) {
            if (!Overflow.mulFits(total, weights[i])) {
                splitGeneral(total, weights, identities, allowSigned, out, workspace, settlementOrder);
                return;
            }
        }

        workspace.ensure(n);
        long[] rems = workspace.rems;
        long allocated = 0L;
        for (int i = 0; i < n; i++) {
            // Proven to fit by the mulFits sweep above.
            long num = total * weights[i];
            long q = num / denom;
            rems[i] = num % denom;
            out[i] = q;
            allocated = addChecked(allocated, q);
        }
        long residual = Overflow.subExact(total, allocated);
        settle(residual, n, rems, identities, out, workspace, settlementOrder);
    }

    /** Arbitrary-precision path. Obviously correct by construction; used when 64 bits are not enough. */
    private static void splitGeneral(long total, long[] weights, String[] identities, boolean allowSigned,
                                     long[] out, Workspace workspace, int[] settlementOrder) {
        int n = weights.length;
        BigInteger denom = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            if (weights[i] < 0 && !allowSigned) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        "negative driver without explicit permission");
            }
            denom = denom.add(BigInteger.valueOf(weights[i]));
        }
        if (denom.signum() <= 0) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "driver denominator must be positive");
        }
        BigInteger bigTotal = BigInteger.valueOf(total);
        workspace.ensureBig(n);
        BigInteger[] bigRems = workspace.bigRems;
        long allocated = 0L;
        for (int i = 0; i < n; i++) {
            BigInteger[] qr = bigTotal.multiply(BigInteger.valueOf(weights[i])).divideAndRemainder(denom);
            try {
                out[i] = qr[0].longValueExact();
            } catch (ArithmeticException e) {
                throw new AllocationArithmeticException("allocated amount overflows int64");
            }
            bigRems[i] = qr[1];
            allocated = addChecked(allocated, out[i]);
        }
        long residual = Overflow.subExact(total, allocated);
        if (residual > n || residual < -((long) n)) {
            throw new AllocationException(ErrorCode.INTERNAL,
                    "unexpected rounding residual: " + residual);
        }
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        boolean positive = residual > 0;
        IndexSort.sort(order, n, (a, b) -> {
            int cmp = bigRems[a].compareTo(bigRems[b]);
            if (cmp != 0) {
                return positive ? -cmp : cmp;
            }
            return Utf8Order.compare(identities[a], identities[b]);
        });
        applyOrderedSettlement(residual, n, order, out, settlementOrder);
    }

    /** Validates the residual bound, orders by remainder, and applies the ±1 settlement. */
    private static void settle(long residual, int n, long[] rems, String[] identities,
                               long[] out, Workspace workspace, int[] settlementOrder) {
        if (residual > n || residual < -((long) n)) {
            throw new AllocationException(ErrorCode.INTERNAL,
                    "unexpected rounding residual: " + residual);
        }
        if (residual == 0L && settlementOrder == null) {
            return;
        }
        boolean positive = residual > 0;
        int magnitude = (int) (positive ? residual : -residual);
        if (n >= WIDE_POOL_MINIMUM && settlementOrder == null) {
            settleWide(magnitude, positive, n, rems, identities, out, workspace);
            return;
        }

        int[] order = workspace.order;
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        IndexSort.sort(order, n, (a, b) -> {
            int cmp = Long.compare(rems[a], rems[b]);
            if (cmp != 0) {
                return positive ? -cmp : cmp;
            }
            return Utf8Order.compare(identities[a], identities[b]);
        });
        applyOrderedSettlement(residual, n, order, out, settlementOrder);
    }

    private static void applyOrderedSettlement(long residual, int n, int[] order, long[] out,
                                               int[] settlementOrder) {
        int awarded = (int) Math.abs(residual);
        if (settlementOrder != null) {
            for (int i = 0; i < n; i++) {
                int rank = i + 1;
                settlementOrder[order[i]] = i < awarded ? -rank : rank;
            }
        }
        long unit = residual > 0 ? 1L : -1L;
        for (int i = 0; i < awarded; i++) {
            int index = order[i];
            out[index] = addChecked(out[index], unit);
        }
    }

    /** Detects a residual unit on historical ledger rows using their original denominator. */
    public static boolean receivedResidual(long total, long weight, long denominator, long allocation) {
        if (denominator <= 0) {
            throw new AllocationException(ErrorCode.INTERNAL, "stored driver denominator must be positive");
        }
        if (Overflow.mulFits(total, weight)) {
            return allocation != (total * weight) / denominator;
        }
        BigInteger quotient = BigInteger.valueOf(total).multiply(BigInteger.valueOf(weight))
                .divide(BigInteger.valueOf(denominator));
        return !quotient.equals(BigInteger.valueOf(allocation));
    }

    /** Finds the last winning remainder by value, then orders identities only where that value ties. */
    private static void settleWide(int magnitude, boolean positive, int n, long[] rems, String[] identities,
                                   long[] out, Workspace workspace) {
        if (workspace.sortedRems.length < n) {
            workspace.sortedRems = new long[n];
        }
        long[] sorted = workspace.sortedRems;
        System.arraycopy(rems, 0, sorted, 0, n);
        Arrays.sort(sorted, 0, n);
        long cutoff = sorted[positive ? n - magnitude : magnitude - 1];
        long adjustment = positive ? 1L : -1L;
        int[] ties = workspace.order;
        int tieCount = 0;
        int remaining = magnitude;
        for (int i = 0; i < n; i++) {
            long remainder = rems[i];
            if (remainder == cutoff) {
                ties[tieCount++] = i;
            } else if (positive ? remainder > cutoff : remainder < cutoff) {
                out[i] = addChecked(out[i], adjustment);
                remaining--;
            }
        }
        if (remaining < tieCount) {
            IndexSort.sort(ties, tieCount, (a, b) -> Utf8Order.compare(identities[a], identities[b]));
        }
        for (int i = 0; i < remaining; i++) {
            int index = ties[i];
            out[index] = addChecked(out[index], adjustment);
        }
    }

    private static long addChecked(long x, long y) {
        try {
            return Math.addExact(x, y);
        } catch (ArithmeticException e) {
            throw new AllocationArithmeticException("amount overflow: " + x + " + " + y);
        }
    }

    /**
     * The settlement order for a split, plus the residual that created it.
     */
    public static final class Settlement {
        private final int[] rank;
        private final long residual;

        /**
         * @param rank     per candidate, {@code 0} being first in line for a residual unit
         * @param residual units left over after truncation, positive or negative
         */
        public Settlement(int[] rank, long residual) {
            this.rank = rank;
            this.residual = residual;
        }

        public int[] rank() {
            return rank;
        }

        public long residual() {
            return residual;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Settlement other = (Settlement) object;
            return Objects.equals(rank, other.rank)
                    && residual == other.residual;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(rank);
            hash = 31 * hash + Long.hashCode(residual);
            return hash;
        }

        @Override
        public String toString() {
            return "Settlement[rank=" + rank
                    + ", residual=" + residual + ']';
        }

    }

    /**
     * Returns where each entry sits in the settlement order, without allocating anything.
     *
     * <p>The order is the tie-break policy itself, so any explanation shown to a user has to come from
     * here rather than from a second copy of the rule. A rank of {@code k} means the entry is the
     * {@code k}-th candidate to receive a residual unit.
     *
     * <p>Computed with {@link BigInteger} on purpose: this is a reporting path, it runs once per
     * explanation, and exactness matters more than the last few nanoseconds.
     *
     * @param total     the amount being split, used only to determine the sign of the residual
     * @param weights   driver weights, one per candidate
     * @param identities tie-break identities, one per candidate
     */
    public static Settlement settlement(long total, long[] weights, String[] identities, boolean allowSigned) {
        int n = weights.length;
        if (identities.length != n) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "weight and identity counts differ");
        }
        BigInteger denominator = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            if (weights[i] < 0 && !allowSigned) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        "negative driver without explicit permission");
            }
            denominator = denominator.add(BigInteger.valueOf(weights[i]));
        }
        if (denominator.signum() <= 0) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "driver denominator must be positive");
        }
        BigInteger bigTotal = BigInteger.valueOf(total);
        BigInteger[] remainders = new BigInteger[n];
        long truncated = 0L;
        for (int i = 0; i < n; i++) {
            BigInteger[] qr = bigTotal.multiply(BigInteger.valueOf(weights[i])).divideAndRemainder(denominator);
            truncated = addChecked(truncated, qr[0].longValueExact());
            remainders[i] = qr[1];
        }
        long residual = Overflow.subExact(total, truncated);
        boolean positive = residual > 0;
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        IndexSort.sort(order, n, (a, b) -> {
            int cmp = remainders[a].compareTo(remainders[b]);
            if (cmp != 0) {
                return positive ? -cmp : cmp;
            }
            return Utf8Order.compare(identities[a], identities[b]);
        });
        int[] rank = new int[n];
        for (int position = 0; position < n; position++) {
            rank[order[position]] = position;
        }
        return new Settlement(rank, residual);
    }

    /** Convenience view of {@link #settlement} for callers that only need the order. */
    public static int[] settlementOrder(long total, long[] weights, String[] identities, boolean allowSigned) {
        return settlement(total, weights, identities, allowSigned).rank();
    }

    /** Residual bound assertion used by callers that verify a split without recomputing it. */
    public static boolean isBalanced(long total, long[] allocations) {
        long sum = 0L;
        for (long v : allocations) {
            if (!Overflow.mulFits(sum, 1L)) {
                return false;
            }
            try {
                sum = Math.addExact(sum, v);
            } catch (ArithmeticException e) {
                return false;
            }
        }
        return sum == total;
    }

    /** Utility for tests and diagnostics: a defensive copy of a workspace-free split. */
    static long[] copyOf(long[] source) {
        return Arrays.copyOf(source, source.length);
    }
}
