package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Target derivation rule for one dimension. */
public final class TargetSpec {
    private final TargetMode mode;
    private final List<String> include;
    private final List<String> exclude;
    private final String value;
    private final boolean requireDriver;

    public TargetSpec(
            TargetMode mode,
            List<String> include,
            List<String> exclude,
            String value,
            boolean requireDriver) {
        include = include == null ? Collections.emptyList() : ImmutableCollections.listCopy(include);
        exclude = exclude == null ? Collections.emptyList() : ImmutableCollections.listCopy(exclude);
        this.mode = mode;
        this.include = include;
        this.exclude = exclude;
        this.value = value;
        this.requireDriver = requireDriver;
    }

    public TargetMode mode() {
        return mode;
    }

    public List<String> include() {
        return include;
    }

    public List<String> exclude() {
        return exclude;
    }

    public String value() {
        return value;
    }

    public boolean requireDriver() {
        return requireDriver;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        TargetSpec other = (TargetSpec) object;
        return Objects.equals(mode, other.mode)
                && Objects.equals(include, other.include)
                && Objects.equals(exclude, other.exclude)
                && Objects.equals(value, other.value)
                && requireDriver == other.requireDriver;
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(mode);
        hash = 31 * hash + Objects.hashCode(include);
        hash = 31 * hash + Objects.hashCode(exclude);
        hash = 31 * hash + Objects.hashCode(value);
        hash = 31 * hash + Boolean.hashCode(requireDriver);
        return hash;
    }

    @Override
    public String toString() {
        return "TargetSpec[mode=" + mode
                + ", include=" + include
                + ", exclude=" + exclude
                + ", value=" + value
                + ", requireDriver=" + requireDriver + ']';
    }

    public TargetSpec(TargetMode mode, List<String> include, List<String> exclude, String value) {
        this(mode, include, exclude, value, false);
    }

    public static TargetSpec source() {
        return new TargetSpec(TargetMode.SOURCE, Collections.emptyList(), Collections.emptyList(), null);
    }

    public static TargetSpec element(String value) {
        return new TargetSpec(TargetMode.ELEMENT, Collections.emptyList(), Collections.emptyList(), value);
    }

    public static TargetSpec include(List<String> members) {
        return new TargetSpec(TargetMode.INCLUDE, members, Collections.emptyList(), null);
    }

    /** True when this dimension takes the target member from the driver row. */
    public boolean isDriverDerived() {
        return mode == TargetMode.INCLUDE || mode == TargetMode.INCLUDE_EXCLUDE || mode == TargetMode.DRIVER;
    }
}
