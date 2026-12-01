package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A complete allocation rule document ({@code allocation-ir/2.0}).
 *
 * <p>Immutable by construction: a published rule is a control document, and a run must record the exact
 * SHA-256 of the bytes it executed. Mutating a spec in place would break that chain.
 */
public final class AllocationSpec {
    private final String schema;
    private final String roundingPolicy;
    private final String name;
    private final int precision;
    private final List<String> dimensions;
    private final List<String> immutableDimensions;
    private final Map<String, Map<String, List<String>>> hierarchies;
    private final Map<String, String> amountDatasets;
    private final Map<String, String> driverDatasets;
    private final List<StageSpec> stages;

    /**
     * @param precision            decimal places for amounts, 0..6
     * @param dimensions           ordered business dimensions; the order defines the canonical key
     * @param immutableDimensions  dimensions that may never change value
     * @param hierarchies         dimension to member to children, expanded before filtering
     * @param amountDatasets      dataset name to relative path, for source amounts
     * @param driverDatasets      dataset name to relative path, for weights
     */
    public AllocationSpec(
            String schema,
            String roundingPolicy,
            String name,
            int precision,
            List<String> dimensions,
            List<String> immutableDimensions,
            Map<String, Map<String, List<String>>> hierarchies,
            Map<String, String> amountDatasets,
            Map<String, String> driverDatasets,
            List<StageSpec> stages) {
        dimensions = dimensions == null ? Collections.emptyList() : ImmutableCollections.listCopy(dimensions);
        immutableDimensions = immutableDimensions == null ? Collections.emptyList() : ImmutableCollections.listCopy(immutableDimensions);
        Map<String, Map<String, List<String>>> hierCopy = new LinkedHashMap<>();
        if (hierarchies != null) {
            for (Map.Entry<String, Map<String, List<String>>> entry : hierarchies.entrySet()) {
                Map<String, List<String>> inner = new LinkedHashMap<>();
                for (Map.Entry<String, List<String>> child : entry.getValue().entrySet()) {
                    inner.put(child.getKey(), ImmutableCollections.listCopy(child.getValue()));
                }
                hierCopy.put(entry.getKey(), ImmutableCollections.mapCopy(inner));
            }
        }
        hierarchies = ImmutableCollections.mapCopy(hierCopy);
        amountDatasets = amountDatasets == null ? Collections.emptyMap() : ImmutableCollections.mapCopy(amountDatasets);
        driverDatasets = driverDatasets == null ? Collections.emptyMap() : ImmutableCollections.mapCopy(driverDatasets);
        stages = stages == null ? Collections.emptyList() : ImmutableCollections.listCopy(stages);
        this.schema = schema;
        this.roundingPolicy = roundingPolicy;
        this.name = name;
        this.precision = precision;
        this.dimensions = dimensions;
        this.immutableDimensions = immutableDimensions;
        this.hierarchies = hierarchies;
        this.amountDatasets = amountDatasets;
        this.driverDatasets = driverDatasets;
        this.stages = stages;
    }

    public String schema() {
        return schema;
    }

    public String roundingPolicy() {
        return roundingPolicy;
    }

    public String name() {
        return name;
    }

    public int precision() {
        return precision;
    }

    public List<String> dimensions() {
        return dimensions;
    }

    public List<String> immutableDimensions() {
        return immutableDimensions;
    }

    public Map<String, Map<String, List<String>>> hierarchies() {
        return hierarchies;
    }

    public Map<String, String> amountDatasets() {
        return amountDatasets;
    }

    public Map<String, String> driverDatasets() {
        return driverDatasets;
    }

    public List<StageSpec> stages() {
        return stages;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        AllocationSpec other = (AllocationSpec) object;
        return Objects.equals(schema, other.schema)
                && Objects.equals(roundingPolicy, other.roundingPolicy)
                && Objects.equals(name, other.name)
                && precision == other.precision
                && Objects.equals(dimensions, other.dimensions)
                && Objects.equals(immutableDimensions, other.immutableDimensions)
                && Objects.equals(hierarchies, other.hierarchies)
                && Objects.equals(amountDatasets, other.amountDatasets)
                && Objects.equals(driverDatasets, other.driverDatasets)
                && Objects.equals(stages, other.stages);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(schema);
        hash = 31 * hash + Objects.hashCode(roundingPolicy);
        hash = 31 * hash + Objects.hashCode(name);
        hash = 31 * hash + Integer.hashCode(precision);
        hash = 31 * hash + Objects.hashCode(dimensions);
        hash = 31 * hash + Objects.hashCode(immutableDimensions);
        hash = 31 * hash + Objects.hashCode(hierarchies);
        hash = 31 * hash + Objects.hashCode(amountDatasets);
        hash = 31 * hash + Objects.hashCode(driverDatasets);
        hash = 31 * hash + Objects.hashCode(stages);
        return hash;
    }

    @Override
    public String toString() {
        return "AllocationSpec[schema=" + schema
                + ", roundingPolicy=" + roundingPolicy
                + ", name=" + name
                + ", precision=" + precision
                + ", dimensions=" + dimensions
                + ", immutableDimensions=" + immutableDimensions
                + ", hierarchies=" + hierarchies
                + ", amountDatasets=" + amountDatasets
                + ", driverDatasets=" + driverDatasets
                + ", stages=" + stages + ']';
    }

    /** Accepted schema identifier. */
    public static final String SCHEMA = "allocation-ir/2.0";

    /** Accepted rounding policy; absent means this one. */
    public static final String ROUNDING_LARGEST_REMAINDER_IDENTITY = "LARGEST_REMAINDER_IDENTITY";

    /** Synthetic member standing in for a collapsed ({@code TOTAL}) dimension. */
    public static final String POOL_MEMBER = "__POOL__";

    /** Scale of share and weight fractions. */
    public static final long UNIT = 1_000_000L;

    public boolean hasDimension(String name) {
        return dimensions.contains(name);
    }

    public boolean isImmutable(String name) {
        return immutableDimensions.contains(name);
    }

    /** Index of a dimension in the canonical key order, or -1. */
    public int dimensionIndex(String name) {
        return dimensions.indexOf(name);
    }
}
