package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One node of the allocation DAG.
 */
public final class StageSpec {
    private final StageOperation operation;
    private final String id;
    private final List<InputEdge> inputs;
    private final SourceSpec source;
    private final Map<String, TargetSpec> target;
    private final List<String> conservationKeys;
    private final List<AllocationRule> allocations;
    private final Boolean enabled;

    /**
     * @param operation        {@code null} means {@link StageOperation#ALLOCATE}
     * @param id               stable stage identifier
     * @param inputs           incoming edges; at least one is required
     * @param source           how rows are filtered and grouped
     * @param target           per-dimension target derivation, must cover every dimension
     * @param conservationKeys dimensions asserted unchanged across the stage
     * @param allocations      allocation rules, required when the stage allocates
     * @param enabled          {@code null} means enabled; a disabled stage behaves as {@code PASS}
     */
    public StageSpec(
            StageOperation operation,
            String id,
            List<InputEdge> inputs,
            SourceSpec source,
            Map<String, TargetSpec> target,
            List<String> conservationKeys,
            List<AllocationRule> allocations,
            Boolean enabled) {
        inputs = inputs == null ? Collections.emptyList() : ImmutableCollections.listCopy(inputs);
        Map<String, TargetSpec> targetCopy = new LinkedHashMap<>();
        if (target != null) {
            targetCopy.putAll(target);
        }
        target = ImmutableCollections.mapCopy(targetCopy);
        conservationKeys = conservationKeys == null ? Collections.emptyList() : ImmutableCollections.listCopy(conservationKeys);
        allocations = allocations == null ? Collections.emptyList() : ImmutableCollections.listCopy(allocations);
        this.operation = operation;
        this.id = id;
        this.inputs = inputs;
        this.source = source;
        this.target = target;
        this.conservationKeys = conservationKeys;
        this.allocations = allocations;
        this.enabled = enabled;
    }

    public StageOperation operation() {
        return operation;
    }

    public String id() {
        return id;
    }

    public List<InputEdge> inputs() {
        return inputs;
    }

    public SourceSpec source() {
        return source;
    }

    public Map<String, TargetSpec> target() {
        return target;
    }

    public List<String> conservationKeys() {
        return conservationKeys;
    }

    public List<AllocationRule> allocations() {
        return allocations;
    }

    public Boolean enabled() {
        return enabled;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        StageSpec other = (StageSpec) object;
        return Objects.equals(operation, other.operation)
                && Objects.equals(id, other.id)
                && Objects.equals(inputs, other.inputs)
                && Objects.equals(source, other.source)
                && Objects.equals(target, other.target)
                && Objects.equals(conservationKeys, other.conservationKeys)
                && Objects.equals(allocations, other.allocations)
                && Objects.equals(enabled, other.enabled);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(operation);
        hash = 31 * hash + Objects.hashCode(id);
        hash = 31 * hash + Objects.hashCode(inputs);
        hash = 31 * hash + Objects.hashCode(source);
        hash = 31 * hash + Objects.hashCode(target);
        hash = 31 * hash + Objects.hashCode(conservationKeys);
        hash = 31 * hash + Objects.hashCode(allocations);
        hash = 31 * hash + Objects.hashCode(enabled);
        return hash;
    }

    @Override
    public String toString() {
        return "StageSpec[operation=" + operation
                + ", id=" + id
                + ", inputs=" + inputs
                + ", source=" + source
                + ", target=" + target
                + ", conservationKeys=" + conservationKeys
                + ", allocations=" + allocations
                + ", enabled=" + enabled + ']';
    }

    public StageOperation operationOrDefault() {
        return operation == null ? StageOperation.ALLOCATE : operation;
    }

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public TargetSpec target(String dimension) {
        TargetSpec spec = target.get(dimension);
        return spec == null ? TargetSpec.source() : spec;
    }

    /** True when this stage actually splits pools. */
    public boolean allocates() {
        return isEnabled() && operationOrDefault() == StageOperation.ALLOCATE;
    }
}
