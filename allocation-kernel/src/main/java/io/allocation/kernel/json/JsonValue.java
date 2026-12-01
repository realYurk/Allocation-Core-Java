package io.allocation.kernel.json;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable JSON tree.
 *
 * <p>Numbers keep their original text. Parsing them into {@code double} would silently destroy an
 * amount; the rule format contains no floating-point numbers today, and the only correct way to keep
 * that invariant is to never convert.
 */
public interface JsonValue {

    /** Object with insertion-ordered fields, so serialisation is reproducible. */
    final class Obj implements JsonValue {
        private final Map<String, JsonValue> fields;

        public Obj(Map<String, JsonValue> fields) {
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
            this.fields = fields;
        }

        public Map<String, JsonValue> fields() {
            return fields;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Obj other = (Obj) object;
            return Objects.equals(fields, other.fields);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(fields);
        }

        @Override
        public String toString() {
            return "Obj[fields=" + fields + ']';
        }

        public boolean has(String name) {
            return fields.containsKey(name);
        }

        public JsonValue get(String name) {
            return fields.get(name);
        }

        public java.util.Set<String> names() {
            return fields.keySet();
        }
    }

    /** Array of values. */
    final class Arr implements JsonValue {
        private final List<JsonValue> items;

        public Arr(List<JsonValue> items) {
            items = ImmutableCollections.listCopy(items);
            this.items = items;
        }

        public List<JsonValue> items() {
            return items;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Arr other = (Arr) object;
            return Objects.equals(items, other.items);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(items);
        }

        @Override
        public String toString() {
            return "Arr[items=" + items + ']';
        }

        public int size() {
            return items.size();
        }

        public JsonValue at(int index) {
            return items.get(index);
        }
    }

    /** String, already unescaped. */
    final class Str implements JsonValue {
        private final String value;

        public Str(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Str other = (Str) object;
            return Objects.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(value);
        }

        @Override
        public String toString() {
            return "Str[value=" + value + ']';
        }

    }

    /** Number, retained as its original lexical form. */
    final class Num implements JsonValue {
        private final String raw;

        public Num(String raw) {
            this.raw = raw;
        }

        public String raw() {
            return raw;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Num other = (Num) object;
            return Objects.equals(raw, other.raw);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(raw);
        }

        @Override
        public String toString() {
            return "Num[raw=" + raw + ']';
        }

    }

    /** Boolean. */
    final class Bool implements JsonValue {
        private final boolean value;

        public Bool(boolean value) {
            this.value = value;
        }

        public boolean value() {
            return value;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Bool other = (Bool) object;
            return value == other.value;
        }

        @Override
        public int hashCode() {
            return Boolean.hashCode(value);
        }

        @Override
        public String toString() {
            return "Bool[value=" + value + ']';
        }

    }

    /** JSON {@code null}. */
    final class Null implements JsonValue {
        public static final Null INSTANCE = new Null();

        private Null() {
        }

        @Override
        public String toString() {
            return "null";
        }
    }

    /** Convenience factory for an empty object. */
    static Obj emptyObject() {
        return new Obj(Collections.emptyMap());
    }

    /** Convenience factory for an array from varargs. */
    static Arr arrayOf(JsonValue... values) {
        List<JsonValue> list = new ArrayList<>(values.length);
        Collections.addAll(list, values);
        return new Arr(list);
    }
}
