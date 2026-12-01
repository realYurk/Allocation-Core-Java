package io.allocation.kernel.exec;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.json.JsonValue;
import io.allocation.kernel.money.Decimal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable outcome of a run.
 *
 * <p>The summary is the receipt. It records what was read (content hashes), what was produced (row
 * counts and totals) and whether the books balanced — enough for an auditor to reproduce the run from
 * the archived inputs without trusting the person who ran it.
 */
public final class RunSummary {
    private final Map<String, String> dataSha256;
    private final String schema;
    private final String engine;
    private final String name;
    private final String ruleSha256;
    private final String startedUtc;
    private final List<StageSummary> stages;
    private final long inputAmount;
    private final long outputAmount;
    private final int precision;
    private final long poolChecks;
    private final long outputRows;
    private final long terminalRows;
    private final long ledgerRows;
    private final String status;
    private final List<RunSink.Warning> warnings;

    public RunSummary(
            Map<String, String> dataSha256,
            String schema,
            String engine,
            String name,
            String ruleSha256,
            String startedUtc,
            List<StageSummary> stages,
            long inputAmount,
            long outputAmount,
            int precision,
            long poolChecks,
            long outputRows,
            long terminalRows,
            long ledgerRows,
            String status,
            List<RunSink.Warning> warnings) {
        dataSha256 = ImmutableCollections.mapCopy(dataSha256);
        stages = ImmutableCollections.listCopy(stages);
        warnings = ImmutableCollections.listCopy(warnings);
        this.dataSha256 = dataSha256;
        this.schema = schema;
        this.engine = engine;
        this.name = name;
        this.ruleSha256 = ruleSha256;
        this.startedUtc = startedUtc;
        this.stages = stages;
        this.inputAmount = inputAmount;
        this.outputAmount = outputAmount;
        this.precision = precision;
        this.poolChecks = poolChecks;
        this.outputRows = outputRows;
        this.terminalRows = terminalRows;
        this.ledgerRows = ledgerRows;
        this.status = status;
        this.warnings = warnings;
    }

    public Map<String, String> dataSha256() {
        return dataSha256;
    }

    public String schema() {
        return schema;
    }

    public String engine() {
        return engine;
    }

    public String name() {
        return name;
    }

    public String ruleSha256() {
        return ruleSha256;
    }

    public String startedUtc() {
        return startedUtc;
    }

    public List<StageSummary> stages() {
        return stages;
    }

    public long inputAmount() {
        return inputAmount;
    }

    public long outputAmount() {
        return outputAmount;
    }

    public int precision() {
        return precision;
    }

    public long poolChecks() {
        return poolChecks;
    }

    public long outputRows() {
        return outputRows;
    }

    public long terminalRows() {
        return terminalRows;
    }

    public long ledgerRows() {
        return ledgerRows;
    }

    public String status() {
        return status;
    }

    public List<RunSink.Warning> warnings() {
        return warnings;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        RunSummary other = (RunSummary) object;
        return Objects.equals(dataSha256, other.dataSha256)
                && Objects.equals(schema, other.schema)
                && Objects.equals(engine, other.engine)
                && Objects.equals(name, other.name)
                && Objects.equals(ruleSha256, other.ruleSha256)
                && Objects.equals(startedUtc, other.startedUtc)
                && Objects.equals(stages, other.stages)
                && inputAmount == other.inputAmount
                && outputAmount == other.outputAmount
                && precision == other.precision
                && poolChecks == other.poolChecks
                && outputRows == other.outputRows
                && terminalRows == other.terminalRows
                && ledgerRows == other.ledgerRows
                && Objects.equals(status, other.status)
                && Objects.equals(warnings, other.warnings);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(dataSha256);
        hash = 31 * hash + Objects.hashCode(schema);
        hash = 31 * hash + Objects.hashCode(engine);
        hash = 31 * hash + Objects.hashCode(name);
        hash = 31 * hash + Objects.hashCode(ruleSha256);
        hash = 31 * hash + Objects.hashCode(startedUtc);
        hash = 31 * hash + Objects.hashCode(stages);
        hash = 31 * hash + Long.hashCode(inputAmount);
        hash = 31 * hash + Long.hashCode(outputAmount);
        hash = 31 * hash + Integer.hashCode(precision);
        hash = 31 * hash + Long.hashCode(poolChecks);
        hash = 31 * hash + Long.hashCode(outputRows);
        hash = 31 * hash + Long.hashCode(terminalRows);
        hash = 31 * hash + Long.hashCode(ledgerRows);
        hash = 31 * hash + Objects.hashCode(status);
        hash = 31 * hash + Objects.hashCode(warnings);
        return hash;
    }

    @Override
    public String toString() {
        return "RunSummary[dataSha256=" + dataSha256
                + ", schema=" + schema
                + ", engine=" + engine
                + ", name=" + name
                + ", ruleSha256=" + ruleSha256
                + ", startedUtc=" + startedUtc
                + ", stages=" + stages
                + ", inputAmount=" + inputAmount
                + ", outputAmount=" + outputAmount
                + ", precision=" + precision
                + ", poolChecks=" + poolChecks
                + ", outputRows=" + outputRows
                + ", terminalRows=" + terminalRows
                + ", ledgerRows=" + ledgerRows
                + ", status=" + status
                + ", warnings=" + warnings + ']';
    }

    /** Per-stage totals. */
    public static final class StageSummary {
        private final String stage;
        private final long input;
        private final long output;
        private final int pools;
        private final long outputRows;

        public StageSummary(String stage, long input, long output, int pools, long outputRows) {
            this.stage = stage;
            this.input = input;
            this.output = output;
            this.pools = pools;
            this.outputRows = outputRows;
        }

        public String stage() {
            return stage;
        }

        public long input() {
            return input;
        }

        public long output() {
            return output;
        }

        public int pools() {
            return pools;
        }

        public long outputRows() {
            return outputRows;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            StageSummary other = (StageSummary) object;
            return Objects.equals(stage, other.stage)
                    && input == other.input
                    && output == other.output
                    && pools == other.pools
                    && outputRows == other.outputRows;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(stage);
            hash = 31 * hash + Long.hashCode(input);
            hash = 31 * hash + Long.hashCode(output);
            hash = 31 * hash + Integer.hashCode(pools);
            hash = 31 * hash + Long.hashCode(outputRows);
            return hash;
        }

        @Override
        public String toString() {
            return "StageSummary[stage=" + stage
                    + ", input=" + input
                    + ", output=" + output
                    + ", pools=" + pools
                    + ", outputRows=" + outputRows + ']';
        }

    }

    public boolean passed() {
        return "PASS".equals(status);
    }

    /** Serialises to the reference summary layout, field order included. */
    public String toJson() {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        Map<String, JsonValue> hashes = new LinkedHashMap<>();
        List<String> labels = new ArrayList<>(dataSha256.keySet());
        labels.sort(io.allocation.kernel.coord.Utf8Order::compare);
        for (String label : labels) {
            hashes.put(label, new JsonValue.Str(dataSha256.get(label)));
        }
        fields.put("data_sha256", new JsonValue.Obj(hashes));
        fields.put("schema", new JsonValue.Str(schema));
        fields.put("engine", new JsonValue.Str(engine));
        fields.put("name", new JsonValue.Str(name));
        fields.put("rule_sha256", new JsonValue.Str(ruleSha256));
        fields.put("started_utc", new JsonValue.Str(startedUtc));
        List<JsonValue> stageValues = new ArrayList<>(stages.size());
        for (StageSummary stage : stages) {
            Map<String, JsonValue> s = new LinkedHashMap<>();
            s.put("stage", new JsonValue.Str(stage.stage()));
            s.put("input", new JsonValue.Str(Decimal.format(stage.input(), precision)));
            s.put("output", new JsonValue.Str(Decimal.format(stage.output(), precision)));
            s.put("pools", new JsonValue.Num(Integer.toString(stage.pools())));
            s.put("output_rows", new JsonValue.Num(Long.toString(stage.outputRows())));
            stageValues.add(new JsonValue.Obj(s));
        }
        fields.put("stages", new JsonValue.Arr(stageValues));
        fields.put("input_amount", new JsonValue.Str(Decimal.format(inputAmount, precision)));
        fields.put("output_amount", new JsonValue.Str(Decimal.format(outputAmount, precision)));
        fields.put("pool_checks", new JsonValue.Num(Long.toString(poolChecks)));
        fields.put("output_rows", new JsonValue.Num(Long.toString(outputRows)));
        fields.put("terminal_rows", new JsonValue.Num(Long.toString(terminalRows)));
        fields.put("ledger_rows", new JsonValue.Num(Long.toString(ledgerRows)));
        fields.put("status", new JsonValue.Str(status));
        return io.allocation.kernel.json.Json.writeIndented(new JsonValue.Obj(fields), "  ") + "\n";
    }
}
