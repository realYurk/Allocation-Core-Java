package io.allocation.kernel.exec;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.coord.CoordKeys;
import io.allocation.kernel.coord.Utf8Order;
import io.allocation.kernel.money.Apportion;
import io.allocation.kernel.money.Overflow;
import io.allocation.kernel.plan.MemberFilter;
import io.allocation.kernel.spec.AllocationRule;
import io.allocation.kernel.spec.AllocationSpec;
import io.allocation.kernel.spec.FilterSpec;
import io.allocation.kernel.spec.StageSpec;
import io.allocation.kernel.spec.TargetMode;
import io.allocation.kernel.spec.TargetSpec;
import io.allocation.kernel.text.Text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Turns one pool into allocated rows.
 *
 * <p>This class holds the two decisions the whole system exists to make reproducible: <em>which targets
 * are eligible</em> and <em>how the remainder is settled</em>. Both are direct transcriptions of the
 * specification, because every "simplification" here has a financial consequence.
 */
final class PoolAllocator {

    private PoolAllocator() {
    }

    /**
     * Pre-computed, thread-safe state for one allocation rule.
     *
     * <p>Driver rows are bucketed once by the dimensions this rule inherits from its pool, so per-pool
     * work is a map lookup rather than a scan. Buckets are immutable after construction and shared
     * across worker threads.
     */
    static final class RuleContext {
        final AllocationRule rule;
        final long share;
        final int[] boundPositions;
        final DriverTable drivers;
        final Map<String, Rows> buckets;
        final MemberFilter[] driverFilters;
        final MemberFilter[] targetChecks;

        private RuleContext(AllocationRule rule, long share, int[] boundPositions, DriverTable drivers,
                            Map<String, Rows> buckets,
                            MemberFilter[] driverFilters, MemberFilter[] targetChecks) {
            this.rule = rule;
            this.share = share;
            this.boundPositions = boundPositions;
            this.drivers = drivers;
            this.buckets = buckets;
            this.driverFilters = driverFilters;
            this.targetChecks = targetChecks;
        }
    }

    /** A growable list of driver row indices, one bucket per pool. */
    static final class Rows {
        int[] data = new int[8];
        int size;

        void add(int row) {
            if (size == data.length) {
                data = java.util.Arrays.copyOf(data, size + (size >> 1) + 1);
            }
            data[size++] = row;
        }

        boolean isEmpty() {
            return size == 0;
        }
    }

    /** Eligible targets for one pool, ordered by canonical key. */
    static final class Candidates {
        private final Coord[] targets;
        private final long[] weights;
        private final String[] keys;

        Candidates(Coord[] targets, long[] weights, String[] keys) {
            this.targets = targets;
            this.weights = weights;
            this.keys = keys;
        }

        public Coord[] targets() {
            return targets;
        }

        public long[] weights() {
            return weights;
        }

        public String[] keys() {
            return keys;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Candidates other = (Candidates) object;
            return Objects.equals(targets, other.targets)
                    && Objects.equals(weights, other.weights)
                    && Objects.equals(keys, other.keys);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(targets);
            hash = 31 * hash + Objects.hashCode(weights);
            hash = 31 * hash + Objects.hashCode(keys);
            return hash;
        }

        @Override
        public String toString() {
            return "Candidates[targets=" + targets
                    + ", weights=" + weights
                    + ", keys=" + keys + ']';
        }

        int size() {
            return keys.length;
        }
    }

    /** Everything one pool produced. Computed entirely off the coordinating thread. */
    static final class Outcome {
        private final long input;
        private final long output;
        private final List<Row> outputs;
        private final List<RunSink.LedgerLine> ledger;

        Outcome(long input, long output, List<Row> outputs, List<RunSink.LedgerLine> ledger) {
            this.input = input;
            this.output = output;
            this.outputs = outputs;
            this.ledger = ledger;
        }

        public long input() {
            return input;
        }

        public long output() {
            return output;
        }

        public List<Row> outputs() {
            return outputs;
        }

        public List<RunSink.LedgerLine> ledger() {
            return ledger;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Outcome other = (Outcome) object;
            return input == other.input
                    && output == other.output
                    && Objects.equals(outputs, other.outputs)
                    && Objects.equals(ledger, other.ledger);
        }

        @Override
        public int hashCode() {
            int hash = Long.hashCode(input);
            hash = 31 * hash + Long.hashCode(output);
            hash = 31 * hash + Objects.hashCode(outputs);
            hash = 31 * hash + Objects.hashCode(ledger);
            return hash;
        }

        @Override
        public String toString() {
            return "Outcome[input=" + input
                    + ", output=" + output
                    + ", outputs=" + outputs
                    + ", ledger=" + ledger + ']';
        }

    }

    // ---------------------------------------------------------------------------------------------
    // Index construction
    // ---------------------------------------------------------------------------------------------

    /** Builds the per-rule driver index. Called once per rule per stage, never per pool. */
    static RuleContext build(AllocationRule rule, long share, DriverTable drivers,
                             StageSpec stage, AllocationSpec spec, String[] dimensionNames) {
        int dimCount = dimensionNames.length;
        MemberFilter[] driverFilters = new MemberFilter[dimCount];
        for (Map.Entry<String, FilterSpec> entry : rule.driverFilters().entrySet()) {
            int position = spec.dimensionIndex(entry.getKey());
            driverFilters[position] = MemberFilter.compile(dimensionNames[position],
                    entry.getValue(), spec.hierarchies());
        }

        MemberFilter[] targetChecks = new MemberFilter[dimCount];
        int[] requiredMembers = new int[dimCount];
        int requiredCount = 0;
        for (int i = 0; i < dimCount; i++) {
            TargetSpec target = stage.target().get(dimensionNames[i]);
            if (target != null) {
                if (target.mode() == TargetMode.DRIVER || target.requireDriver()) {
                    requiredMembers[requiredCount++] = i;
                } else if (target.isDriverDerived()) {
                    targetChecks[i] = MemberFilter.compile(dimensionNames[i],
                            new FilterSpec(target.include(), target.exclude()), spec.hierarchies());
                }
            }
        }

        int rows = drivers.rowCount();
        int[] bound = new int[0];
        if (rows > 0) {
            int[] tmp = new int[dimCount];
            int count = 0;
            for (int i = 0; i < dimCount; i++) {
                TargetSpec target = stage.target().get(dimensionNames[i]);
                if (target != null && target.mode() == TargetMode.SOURCE
                        && (target.requireDriver() || drivers.has(0, i))) {
                    tmp[count++] = i;
                }
            }
            bound = Arrays.copyOf(tmp, count);
        }

        Map<String, Rows> buckets = new HashMap<>();
        for (int row = 0; row < rows; row++) {
            if (!passesFilters(drivers, row, driverFilters, dimensionNames,
                    "driver filter requires missing column")) {
                continue;
            }
            if (!passesFilters(drivers, row, targetChecks, dimensionNames,
                    "target mode INCLUDE requires missing driver dimension")) {
                continue;
            }
            for (int i = 0; i < requiredCount; i++) {
                int position = requiredMembers[i];
                String member = drivers.member(row, position);
                if (member == null || Text.trimSpace(member).isEmpty() || AllocationSpec.POOL_MEMBER.equals(member)) {
                    throw new AllocationException(ErrorCode.RULE_INVALID,
                            "rule requires a non-empty driver member for " + dimensionNames[position],
                            stage.id(), rule.id(), null, null);
                }
            }
            buckets.computeIfAbsent(CoordKeys.at(drivers.coord(row), bound), k -> new Rows()).add(row);
        }
        return new RuleContext(rule, share, bound, drivers, buckets, driverFilters, targetChecks);
    }

    private static boolean passesFilters(DriverTable drivers, int row, MemberFilter[] filters,
                                         String[] dimensionNames, String missingMessage) {
        for (int i = 0; i < filters.length; i++) {
            MemberFilter filter = filters[i];
            if (filter == null || filter.isNoOp()) {
                continue;
            }
            if (!drivers.has(row, i)) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        missingMessage + " " + dimensionNames[i]);
            }
            if (!filter.test(drivers.member(row, i))) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Candidate construction
    // ---------------------------------------------------------------------------------------------

    /**
     * Derives the eligible targets for {@code pool} and each one's weight.
     *
     * <p>Repeated driver rows for the same target coordinate are <strong>summed</strong>, not
     * deduplicated. That is the reference behaviour, and it is also what makes a duplicated export row
     * double a partner's weight — which is why the engine reports duplicate driver rows as a warning
     * instead of silently accepting them.
     */
    private static Candidates candidates(RuleContext context, StageSpec stage, Coord pool, String[] dimensionNames,
                                         PreviewBudget previewBudget) {
        String bucketKey = CoordKeys.at(pool, context.boundPositions);
        Rows bucket = context.buckets.get(bucketKey);
        if (bucket == null || bucket.isEmpty()) {
            return new Candidates(new Coord[0], new long[0], new String[0]);
        }
        if (previewBudget != null) {
            previewBudget.evaluateDrivers(bucket.size);
        }
        int dimCount = dimensionNames.length;
        DriverTable drivers = context.drivers;
        Map<String, Long> grouped = new HashMap<>(bucket.size * 2);
        Map<String, Coord> targets = new HashMap<>(bucket.size * 2);
        String[] members = new String[dimCount];

        for (int b = 0; b < bucket.size; b++) {
            int row = bucket.data[b];
            boolean good = true;
            for (int i = 0; i < dimCount; i++) {
                TargetSpec target = stage.target().get(dimensionNames[i]);
                if (target == null) {
                    throw new AllocationException(ErrorCode.RULE_INVALID,
                            "missing target for dimension " + dimensionNames[i], stage.id(), null, null, null);
                }
                switch (target.mode()) {
                    case SOURCE: {
                        if (drivers.has(row, i) && !drivers.member(row, i).equals(pool.member(i))) {
                            good = false;
                        }
                        members[i] = pool.member(i);
                        break;
                    }
                    case ELEMENT:
                        members[i] = target.value();
                        break;
                    case INCLUDE:
                    case INCLUDE_EXCLUDE:
                    case DRIVER:
                        members[i] = drivers.member(row, i);
                        break;
                }
                if (!good) {
                    break;
                }
            }
            if (!good) {
                continue;
            }
            long weight = drivers.weight(row);
            if (weight < 0 && !context.rule.allowsSigned()) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        "negative driver requires ALLOW_SIGNED: " + context.rule.id(),
                        stage.id(), context.rule.id(), null, null);
            }
            Coord coord = new Coord(members.clone());
            Long existing = grouped.get(coord.key());
            if (existing == null) {
                grouped.put(coord.key(), weight);
                targets.put(coord.key(), coord);
            } else {
                grouped.put(coord.key(), Overflow.addExact(existing, weight));
            }
        }

        int n = grouped.size();
        String[] keys = grouped.keySet().toArray(new String[0]);
        Arrays.sort(keys, Utf8Order::compare);
        Coord[] outTargets = new Coord[n];
        long[] outWeights = new long[n];
        for (int i = 0; i < n; i++) {
            outTargets[i] = targets.get(keys[i]);
            outWeights[i] = grouped.get(keys[i]);
        }
        return new Candidates(outTargets, outWeights, keys);
    }

    // ---------------------------------------------------------------------------------------------
    // Allocation
    // ---------------------------------------------------------------------------------------------

    static Outcome allocate(StageSpec stage, AllocationSpec spec, String[] dimensionNames,
                            String poolKey, Coord pool, long total, List<RuleContext> contexts,
                            boolean captureOrder, PreviewBudget previewBudget) {
        int ruleCount = contexts.size();
        long[] shares = new long[ruleCount];
        String[] names = new String[ruleCount];
        for (int i = 0; i < ruleCount; i++) {
            shares[i] = contexts.get(i).share;
            names[i] = contexts.get(i).rule.id();
        }
        long[] parts = Apportion.split(total, shares, names, false);

        List<Row> outputs = new ArrayList<>();
        List<RunSink.LedgerLine> ledger = new ArrayList<>();
        long output = 0L;

        for (int r = 0; r < ruleCount; r++) {
            long part = parts[r];
            if (part == 0) {
                continue;
            }
            RuleContext context = contexts.get(r);
            Candidates candidates = candidates(context, stage, pool, dimensionNames, previewBudget);
            if (candidates.size() == 0) {
                throw new AllocationException(ErrorCode.NO_ELIGIBLE_DRIVERS,
                        "has no eligible drivers", stage.id(), context.rule.id(), poolKey, null);
            }
            int[] settlementOrder = captureOrder ? new int[candidates.size()] : null;
            long[] values = captureOrder
                    ? Apportion.splitWithOrder(part, candidates.weights, candidates.keys,
                            context.rule.allowsSigned(), settlementOrder)
                    : Apportion.split(part, candidates.weights, candidates.keys, context.rule.allowsSigned());
            long denominator = 0L;
            for (long weight : candidates.weights) {
                denominator = Overflow.addExact(denominator, weight);
            }
            for (int j = 0; j < values.length; j++) {
                long amount = values[j];
                if (amount == 0) {
                    continue;
                }
                if (previewBudget != null) {
                    previewBudget.checkPendingOutputs(outputs.size() + 1L);
                }
                Coord target = candidates.targets[j];
                for (String immutable : spec.immutableDimensions()) {
                    assertConserved(spec, target, pool, immutable, stage, context, poolKey);
                }
                for (String conserved : stage.conservationKeys()) {
                    assertConserved(spec, target, pool, conserved, stage, context, poolKey);
                }
                output = Overflow.addExact(output, amount);
                String outputId = RowIds.of(stage.id(), poolKey, context.rule.id(), candidates.keys[j]);
                outputs.add(new Row(target, amount, new String[]{outputId}));
                ledger.add(new RunSink.LedgerLine(stage.id(), context.rule.id(), poolKey,
                        candidates.keys[j], outputId, total, part, candidates.weights[j], denominator, amount,
                        captureOrder ? settlementOrder[j] : 0));
            }
        }

        if (output != total) {
            throw new AllocationException(ErrorCode.CONSERVATION_FAILED,
                    "not conserved: " + total + " vs " + output, stage.id(), null, poolKey, null);
        }
        return new Outcome(total, output, outputs, ledger);
    }

    private static void assertConserved(AllocationSpec spec, Coord target, Coord pool, String dimension,
                                        StageSpec stage, RuleContext context, String poolKey) {
        int position = spec.dimensionIndex(dimension);
        if (position < 0) {
            throw new AllocationException(ErrorCode.RULE_INVALID,
                    "unknown conservation dimension " + dimension, stage.id(), context.rule.id(), poolKey, null);
        }
        if (!target.memberOrEmpty(position).equals(pool.memberOrEmpty(position))) {
            throw new AllocationException(ErrorCode.CONSERVATION_FAILED,
                    "conservation dimension " + dimension + " changed",
                    stage.id(), context.rule.id(), poolKey, null);
        }
    }
}
