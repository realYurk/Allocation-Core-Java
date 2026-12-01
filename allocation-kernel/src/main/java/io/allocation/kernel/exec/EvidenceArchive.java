package io.allocation.kernel.exec;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.compat.Streams;
import io.allocation.kernel.compat.TextFiles;
import io.allocation.kernel.io.Digests;
import io.allocation.kernel.json.Json;
import io.allocation.kernel.json.JsonException;
import io.allocation.kernel.json.JsonValue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Integrity manifest for a gzip evidence directory, using the bytes actually stored in the archive. */
public final class EvidenceArchive {

    private static final String SCHEMA = "allocation-evidence/1.0";
    private static final String MANIFEST = "evidence_manifest.json";
    private static final String RULE = "rule.json";
    private static final int MAX_MANIFEST_BYTES = 8 * 1024;
    private static final List<String> FILES = Stream.concat(
            CsvDirectorySink.EVIDENCE_FILES.stream().map(name -> name + ".gz"),
            Stream.of(RULE, "run_summary.json")).collect(ImmutableCollections.toImmutableList());

    private EvidenceArchive() {
    }

    static void write(Path directory, byte[] rule) throws IOException {
        Files.write(directory.resolve(RULE), rule);
        Map<String, JsonValue> hashes = new LinkedHashMap<>();
        for (String name : FILES) {
            hashes.put(name, new JsonValue.Str(Digests.sha256Hex(directory.resolve(name))));
        }
        Map<String, JsonValue> fields = new LinkedHashMap<>();
        fields.put("schema", new JsonValue.Str(SCHEMA));
        fields.put("files", new JsonValue.Obj(hashes));
        TextFiles.writeString(directory.resolve(MANIFEST), Json.writeIndented(new JsonValue.Obj(fields), "  ") + "\n",
                StandardCharsets.UTF_8);
    }

    /** Verifies the manifest and all required files without decompressing the evidence. */
    public static void verify(Path directory) {
        try {
            JsonValue parsed = readManifest(directory);
            if (!(parsed instanceof JsonValue.Obj)) {
                throw invalid("unsupported evidence manifest");
            }
            JsonValue.Obj manifest = (JsonValue.Obj) parsed;
            if (manifest.names().size() != 2 || !manifest.has("files")
                    || !new JsonValue.Str(SCHEMA).equals(manifest.get("schema"))) {
                throw invalid("unsupported evidence manifest");
            }
            JsonValue fileEntries = manifest.get("files");
            if (!(fileEntries instanceof JsonValue.Obj)) {
                throw invalid("evidence manifest has an invalid file list");
            }
            JsonValue.Obj hashes = (JsonValue.Obj) fileEntries;
            if (!hashes.names().equals(ImmutableCollections.setCopy(FILES))) {
                throw invalid("evidence manifest has an invalid file list");
            }
            for (String name : FILES) {
                Path path = requireFile(directory, name);
                JsonValue expected = hashes.get(name);
                if (!(expected instanceof JsonValue.Str)
                        || !((JsonValue.Str) expected).value().equals(Digests.sha256Hex(path))) {
                    throw invalid("evidence checksum mismatch: " + name);
                }
            }
        } catch (IOException e) {
            throw new AllocationException(ErrorCode.INTERNAL, "cannot verify evidence " + directory, e);
        } catch (JsonException e) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "invalid evidence manifest: " + e.getMessage(), e);
        }
    }

    private static JsonValue readManifest(Path directory) throws IOException {
        try (InputStream input = Files.newInputStream(requireFile(directory, MANIFEST))) {
            byte[] bytes = Streams.readAtMost(input, MAX_MANIFEST_BYTES + 1);
            if (bytes.length > MAX_MANIFEST_BYTES) {
                throw invalid("evidence manifest exceeds " + MAX_MANIFEST_BYTES + " bytes");
            }
            return Json.parse(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private static Path requireFile(Path directory, String name) {
        Path path = directory.resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid("missing evidence file: " + name);
        }
        return path;
    }

    private static AllocationException invalid(String detail) {
        return new AllocationException(ErrorCode.RULE_INVALID, detail);
    }
}
