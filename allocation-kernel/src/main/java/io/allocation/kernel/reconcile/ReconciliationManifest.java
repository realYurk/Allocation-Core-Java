package io.allocation.kernel.reconcile;

import io.allocation.kernel.io.Digests;
import io.allocation.kernel.json.Json;
import io.allocation.kernel.json.JsonValue;
import io.allocation.kernel.money.Decimal;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Stable, portable metadata for a published reconciliation directory. */
final class ReconciliationManifest {

    private ReconciliationManifest() {
    }

    static String optionsDigest(ShardedReconciler.Options options) {
        return Digests.sha256Hex(Json.write(options(options)).getBytes(StandardCharsets.UTF_8));
    }

    static void write(Path file, ShardedReconciler.Summary summary, ShardedReconciler.Options options,
                      boolean actualRowDigest, boolean referenceRowDigest, String differencesSha256) throws IOException {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("schema", new JsonValue.Str("allocation-reconcile/1.0"));
        fields.put("options", options(options));
        fields.put("status", new JsonValue.Str(summary.status()));
        addCounts(fields, summary.matched(), summary.differed(), summary.missing(), summary.extra());
        fields.put("actual", input(summary.actualRows(), summary.actualDuplicateRows(), summary.actualTotal(),
                summary.actualSha256(), actualRowDigest));
        fields.put("reference", input(summary.referenceRows(), summary.referenceDuplicateRows(), summary.referenceTotal(),
                summary.referenceSha256(), referenceRowDigest));

        Map<String, JsonValue> differences = new LinkedHashMap<>();
        differences.put("file", new JsonValue.Str(ShardedReconciler.DIFFERENCES_FILE));
        differences.put("sha256", new JsonValue.Str(differencesSha256));

        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("{\n");
            for (Map.Entry<String, JsonValue> field : fields.entrySet()) {
                writeField(out, field.getKey(), field.getValue());
                out.write(",\n");
            }
            // Stream breakdown entries so a high-cardinality account dimension does not duplicate the summary.
            writeArray(out, "accounts", summary.accounts(), ReconciliationManifest::account);
            writeArray(out, "top", summary.top(), ReconciliationManifest::difference);
            writeField(out, "differences", new JsonValue.Obj(differences));
            out.write("\n}\n");
        }
    }

    private static void writeField(BufferedWriter out, String name, JsonValue value) throws IOException {
        out.write("  ");
        out.write(Json.write(new JsonValue.Str(name)));
        out.write(": ");
        out.write(Json.write(value));
    }

    private static <T> void writeArray(BufferedWriter out, String name, List<T> rows,
                                       Function<T, JsonValue.Obj> encode) throws IOException {
        out.write("  ");
        out.write(Json.write(new JsonValue.Str(name)));
        out.write(": [\n");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                out.write(",\n");
            }
            out.write("    ");
            out.write(Json.write(encode.apply(rows.get(i))));
        }
        if (!rows.isEmpty()) {
            out.write('\n');
        }
        out.write("  ],\n");
    }

    private static JsonValue.Obj account(ShardedReconciler.Account account) {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("account", new JsonValue.Str(account.account()));
        addCounts(fields, account.matched(), account.differed(), account.missing(), account.extra());
        return new JsonValue.Obj(fields);
    }

    private static JsonValue.Obj difference(ShardedReconciler.Difference difference) {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("kind", new JsonValue.Str(difference.kind()));
        fields.put("account", new JsonValue.Str(difference.account()));
        fields.put("coordinate", new JsonValue.Str(difference.coordinate()));
        fields.put("reference_amount", new JsonValue.Str(difference.referenceAmount()));
        fields.put("actual_amount", new JsonValue.Str(difference.actualAmount()));
        fields.put("difference", new JsonValue.Str(difference.delta()));
        return new JsonValue.Obj(fields);
    }

    private static JsonValue.Obj options(ShardedReconciler.Options options) {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        List<JsonValue> dimensions = new ArrayList<>(options.dimensions().size());
        for (String dimension : options.dimensions()) {
            dimensions.add(new JsonValue.Str(dimension));
        }
        fields.put("dimensions", new JsonValue.Arr(dimensions));
        fields.put("precision", number(options.precision()));
        fields.put("tolerance", new JsonValue.Str(Decimal.format(options.tolerance(), options.precision())));
        fields.put("duplicate_policy", new JsonValue.Str(options.duplicates().name()));
        fields.put("shards", number(options.shards()));
        fields.put("top_limit", number(options.top()));
        return new JsonValue.Obj(fields);
    }

    private static JsonValue.Obj input(long rows, long duplicateRows, String total, String sha256, boolean rowDigest) {
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("rows", number(rows));
        fields.put("duplicate_rows", number(duplicateRows));
        fields.put("total", new JsonValue.Str(total));
        fields.put("sha256", new JsonValue.Str(sha256));
        fields.put("digest_encoding", new JsonValue.Str(rowDigest ? "row-stream-v1" : "source-bytes"));
        return new JsonValue.Obj(fields);
    }

    private static void addCounts(Map<String, JsonValue> fields, long matched, long differed, long missing, long extra) {
        fields.put("matched", number(matched));
        fields.put("differed", number(differed));
        fields.put("missing", number(missing));
        fields.put("extra", number(extra));
    }

    private static JsonValue.Num number(long value) {
        return new JsonValue.Num(Long.toString(value));
    }
}
