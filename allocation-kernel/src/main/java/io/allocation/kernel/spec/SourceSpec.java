package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** How incoming rows are filtered and grouped into pools. */
public final class SourceSpec {
    private final Map<String, Grouping> grouping;
    private final Map<String, FilterSpec> filters;

    public SourceSpec(Map<String, Grouping> grouping, Map<String, FilterSpec> filters) {
        grouping = grouping == null ? Collections.emptyMap() : ImmutableCollections.mapCopy(grouping);
        Map<String, FilterSpec> copy = new LinkedHashMap<>();
        if (filters != null) {
            copy.putAll(filters);
        }
        filters = ImmutableCollections.mapCopy(copy);
        this.grouping = grouping;
        this.filters = filters;
    }

    public Map<String, Grouping> grouping() {
        return grouping;
    }

    public Map<String, FilterSpec> filters() {
        return filters;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        SourceSpec other = (SourceSpec) object;
        return Objects.equals(grouping, other.grouping)
                && Objects.equals(filters, other.filters);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(grouping);
        hash = 31 * hash + Objects.hashCode(filters);
        return hash;
    }

    @Override
    public String toString() {
        return "SourceSpec[grouping=" + grouping
                + ", filters=" + filters + ']';
    }

    public Grouping groupingOf(String dimension) {
        Grouping g = grouping.get(dimension);
        return g == null ? Grouping.TOTAL : g;
    }
}
