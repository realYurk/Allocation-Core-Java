package io.allocation.kernel.compat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collector;
import java.util.stream.Collectors;

/** Immutable collection snapshots for the Java 8 runtime. */
public final class ImmutableCollections {

    private ImmutableCollections() {
    }

    @SafeVarargs
    public static <T> List<T> list(T... values) {
        if (values.length == 0) {
            return Collections.emptyList();
        }
        List<T> copy = new ArrayList<>(values.length);
        for (T value : values) {
            copy.add(Objects.requireNonNull(value));
        }
        return Collections.unmodifiableList(copy);
    }

    public static <T> List<T> listCopy(Collection<? extends T> values) {
        if (values.isEmpty()) {
            return Collections.emptyList();
        }
        List<T> copy = new ArrayList<>(values.size());
        for (T value : values) {
            copy.add(Objects.requireNonNull(value));
        }
        return Collections.unmodifiableList(copy);
    }

    public static <K, V> Map<K, V> mapCopy(Map<? extends K, ? extends V> values) {
        if (values.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<K, V> copy = new LinkedHashMap<>();
        values.forEach((key, value) -> copy.put(Objects.requireNonNull(key), Objects.requireNonNull(value)));
        return Collections.unmodifiableMap(copy);
    }

    public static <T> Set<T> setCopy(Collection<? extends T> values) {
        Set<T> copy = new LinkedHashSet<>();
        for (T value : values) {
            copy.add(Objects.requireNonNull(value));
        }
        return Collections.unmodifiableSet(copy);
    }

    /** Preserves stream order and accepts null elements. */
    public static <T> Collector<T, ?, List<T>> toImmutableList() {
        return Collectors.collectingAndThen(Collectors.toList(), Collections::unmodifiableList);
    }
}
