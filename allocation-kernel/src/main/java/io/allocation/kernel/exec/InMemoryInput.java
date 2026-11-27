package io.allocation.kernel.exec;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.io.Digests;
import io.allocation.kernel.money.Decimal;
import io.allocation.kernel.spec.AllocationSpec;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Datasets supplied from memory.
 *
 * <p>Each dataset is snapshotted with a content digest so the same input can be used for a preview and
 * an idempotent submission. Dataset names and driver weight fields are the names in the rule.
 */
public final class InMemoryInput implements AllocationInput {

    private final Map<String, Dataset<Row>> amounts;
    private final Map<DriverKey, Dataset<DriverRow>> drivers;

    private InMemoryInput(Map<String, Dataset<Row>> amounts, Map<DriverKey, Dataset<DriverRow>> drivers) {
        this.amounts = amounts;
        this.drivers = drivers;
    }

    /** Creates a builder bound to a spec, so amounts are parsed with the spec's precision. */
    public static Builder builder(AllocationSpec spec) {
        return new Builder(spec);
    }

    @Override
    public List<Row> readAmounts(String dataset) {
        return amountDataset(dataset).rows().stream().map(row -> row.withIds(row.ids())).toList();
    }

    @Override
    public void forEachAmount(String dataset, Consumer<Row> consumer) {
        for (Row row : amountDataset(dataset).rows()) {
            consumer.accept(row.withIds(row.ids()));
        }
    }

    private Dataset<Row> amountDataset(String dataset) {
        Dataset<Row> data = amounts.get(dataset);
        if (data == null) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "unknown amount dataset " + dataset);
        }
        return data;
    }

    @Override
    public List<DriverRow> readDrivers(String dataset, String weightField) {
        Dataset<DriverRow> data = drivers.get(new DriverKey(dataset, weightField));
        if (data == null) {
            throw new AllocationException(ErrorCode.RULE_INVALID,
                    "unknown driver dataset " + dataset + " for weight " + weightField);
        }
        return data.rows();
    }

    @Override
    public String fingerprint(String dataset, String weightField) {
        Dataset<?> data = weightField == null ? amounts.get(dataset) : drivers.get(new DriverKey(dataset, weightField));
        return data == null ? null : data.sha256();
    }

    private record DriverKey(String dataset, String weightField) {
    }

    private record Dataset<T>(List<T> rows, String sha256) {
        private static <T> Dataset<T> snapshot(List<T> rows, RowEncoder<T> encoder) {
            var digest = Digests.sha256();
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                out.writeInt(rows.size());
                for (T row : rows) {
                    encoder.write(out, row);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new Dataset<>(List.copyOf(rows), HexFormat.of().formatHex(digest.digest()));
        }
    }

    @FunctionalInterface
    private interface RowEncoder<T> {
        void write(DataOutputStream out, T row) throws IOException;
    }

    private static void writeCoordinate(DataOutputStream out, Coord coord) throws IOException {
        out.writeInt(coord.size());
        for (int i = 0; i < coord.size(); i++) {
            writeText(out, coord.member(i));
        }
    }

    // The canonical grouping key intentionally collapses absent and empty members. The digest must distinguish them.
    private static void writeText(DataOutputStream out, String text) throws IOException {
        out.writeInt(text == null ? -1 : text.length());
        if (text != null) {
            out.writeChars(text);
        }
    }

    /** Fluent construction helper. */
    public static final class Builder {

        private final AllocationSpec spec;
        private final Map<String, Dataset<Row>> amounts = new LinkedHashMap<>();
        private final Map<DriverKey, Dataset<DriverRow>> drivers = new HashMap<>();
        private int autoId;

        private Builder(AllocationSpec spec) {
            this.spec = spec;
        }

        /** Registers an amount dataset. Rows without an identifier receive a stable ordinal one. */
        public Builder amounts(String dataset, List<Map<String, String>> rows) {
            List<Row> built = new ArrayList<>(rows.size());
            for (Map<String, String> values : rows) {
                built.add(row(values, null));
            }
            return putAmounts(dataset, built);
        }

        /** Reads the supplier once and snapshots the amount rows and their lineage identifiers. */
        public Builder amounts(String dataset, Supplier<List<Row>> rows) {
            List<Row> snapshot = new ArrayList<>();
            for (Row row : rows.get()) {
                snapshot.add(new Row(new Coord(row.coord().members()), row.amount(), row.ids()));
            }
            return putAmounts(dataset, snapshot);
        }

        private Builder putAmounts(String dataset, List<Row> rows) {
            amounts.put(dataset, Dataset.snapshot(rows, (out, row) -> {
                writeCoordinate(out, row.coord());
                out.writeLong(row.amount());
                writeText(out, row.firstId());
            }));
            return this;
        }

        /** Registers a driver dataset. */
        public Builder drivers(String dataset, String weightField, List<Map<String, String>> rows) {
            List<DriverRow> built = new ArrayList<>(rows.size());
            for (Map<String, String> values : rows) {
                built.add(driverRow(values, weightField));
            }
            drivers.put(new DriverKey(dataset, weightField), Dataset.snapshot(built, (out, row) -> {
                writeCoordinate(out, row.coord());
                out.writeLong(row.weight());
            }));
            return this;
        }

        /** Builds one amount row from a coordinate map plus an amount literal. */
        public Row row(Map<String, String> coord, String amountText) {
            String[] members = new String[spec.dimensions().size()];
            for (int i = 0; i < members.length; i++) {
                members[i] = coord.get(spec.dimensions().get(i));
            }
            String text = amountText != null ? amountText : coord.get("amount");
            if (text == null) {
                throw new AllocationException(ErrorCode.AMOUNT_OUT_OF_RANGE, "row is missing an amount");
            }
            long amount = Decimal.parseScaled(text, spec.precision());
            autoId++;
            String id = coord.get("row_id");
            return new Row(new Coord(members), amount, new String[]{id == null ? Integer.toString(autoId) : id});
        }

        /** Builds one driver row from a coordinate map plus a weight literal. */
        public DriverRow driverRow(Map<String, String> coord, String weightField) {
            String[] members = new String[spec.dimensions().size()];
            for (int i = 0; i < members.length; i++) {
                members[i] = coord.get(spec.dimensions().get(i));
            }
            String text = coord.get(weightField);
            if (text == null) {
                throw new AllocationException(ErrorCode.AMOUNT_OUT_OF_RANGE,
                        "driver row is missing weight field " + weightField);
            }
            return new DriverRow(new Coord(members), Decimal.parseScaled(text, 6));
        }

        public InMemoryInput build() {
            return new InMemoryInput(Map.copyOf(amounts), Map.copyOf(drivers));
        }
    }
}
