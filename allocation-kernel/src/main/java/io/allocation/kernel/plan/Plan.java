package io.allocation.kernel.plan;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.spec.AllocationSpec;
import io.allocation.kernel.spec.StageSpec;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A validated execution plan.
 *
 * <p>Produced only by {@link Planner#compile(AllocationSpec)}; the constructor is not public because an
 * unvalidated plan is a liability. {@code ordered} is a deterministic topological order — lexicographic
 * among all currently-ready stages — so two runs of the same document visit stages identically
 * regardless of declaration order or worker count.
 */
public final class Plan {
    private final AllocationSpec spec;
    private final List<StageSpec> ordered;
    private final Map<String, List<Route>> outgoing;

    /**
     * @param ordered  stages in execution order
     * @param outgoing outgoing edges per source (a stage id or an amount dataset name), sorted by target
     */
    public Plan(AllocationSpec spec, List<StageSpec> ordered, Map<String, List<Route>> outgoing) {
        ordered = ImmutableCollections.listCopy(ordered);
        outgoing = ImmutableCollections.mapCopy(outgoing);
        this.spec = spec;
        this.ordered = ordered;
        this.outgoing = outgoing;
    }

    public AllocationSpec spec() {
        return spec;
    }

    public List<StageSpec> ordered() {
        return ordered;
    }

    public Map<String, List<Route>> outgoing() {
        return outgoing;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        Plan other = (Plan) object;
        return Objects.equals(spec, other.spec)
                && Objects.equals(ordered, other.ordered)
                && Objects.equals(outgoing, other.outgoing);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(spec);
        hash = 31 * hash + Objects.hashCode(ordered);
        hash = 31 * hash + Objects.hashCode(outgoing);
        return hash;
    }

    @Override
    public String toString() {
        return "Plan[spec=" + spec
                + ", ordered=" + ordered
                + ", outgoing=" + outgoing + ']';
    }

    /**
     * One outgoing edge.
     */
    public static final class Route {
        private final String to;
        private final long share;

        /**
         * @param to    destination stage id
         * @param share fraction of each upstream row routed here, scaled by 10^6
         */
        public Route(String to, long share) {
            this.to = to;
            this.share = share;
        }

        public String to() {
            return to;
        }

        public long share() {
            return share;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Route other = (Route) object;
            return Objects.equals(to, other.to)
                    && share == other.share;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(to);
            hash = 31 * hash + Long.hashCode(share);
            return hash;
        }

        @Override
        public String toString() {
            return "Route[to=" + to
                    + ", share=" + share + ']';
        }

    }

    /** True when the stage has no outgoing edges, so its output is terminal. */
    public boolean isTerminal(String stageId) {
        List<Route> routes = outgoing.get(stageId);
        return routes == null || routes.isEmpty();
    }

    /** Stage ids in execution order. */
    public List<String> stageIds() {
        return ordered.stream().map(StageSpec::id).collect(ImmutableCollections.toImmutableList());
    }

    /** Returns the stage with the given id, or {@code null}. */
    public StageSpec stage(String id) {
        for (StageSpec stage : ordered) {
            if (stage.id().equals(id)) {
                return stage;
            }
        }
        return null;
    }
}
