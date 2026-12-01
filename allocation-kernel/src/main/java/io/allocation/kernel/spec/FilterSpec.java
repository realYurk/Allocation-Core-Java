package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Include/exclude member lists, expanded through {@code hierarchies} before use.
 *
 * <p>An empty include list means "everything", which is why {@link #isUnrestricted()} exists: an empty
 * include is not the same as an empty selection.
 */
public final class FilterSpec {
    private final List<String> include;
    private final List<String> exclude;

    public FilterSpec(List<String> include, List<String> exclude) {
        include = include == null ? Collections.emptyList() : ImmutableCollections.listCopy(include);
        exclude = exclude == null ? Collections.emptyList() : ImmutableCollections.listCopy(exclude);
        this.include = include;
        this.exclude = exclude;
    }

    public List<String> include() {
        return include;
    }

    public List<String> exclude() {
        return exclude;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        FilterSpec other = (FilterSpec) object;
        return Objects.equals(include, other.include)
                && Objects.equals(exclude, other.exclude);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(include);
        hash = 31 * hash + Objects.hashCode(exclude);
        return hash;
    }

    @Override
    public String toString() {
        return "FilterSpec[include=" + include
                + ", exclude=" + exclude + ']';
    }

    public static FilterSpec empty() {
        return new FilterSpec(Collections.emptyList(), Collections.emptyList());
    }

    public boolean isUnrestricted() {
        return include.isEmpty() && exclude.isEmpty();
    }
}
