package io.allocation.kernel.exec;

import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.io.CsvWriteException;
import io.allocation.kernel.io.CsvWriter;
import io.allocation.kernel.spec.AllocationSpec;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * Writes every artefact as a delimited file in a directory.
 *
 * <p>All files carry a UTF-8 byte-order mark and {@code \n} line endings, and amounts are formatted with
 * the rule's precision. Those three details are what make two runs diffable with {@code diff} rather
 * than with a bespoke comparator, and what make the output identical across operating systems.
 *
 * <p>Instances are single-threaded by contract: the executor calls the sink from its coordinator thread
 * only, so no locking is needed and ordering is guaranteed.
 */
public final class CsvDirectorySink implements RunSink, AutoCloseable {

    static final List<String> EVIDENCE_FILES = ImmutableCollections.list(
            "results.csv", "ledger.csv", "source_to_pool.csv", "reconciliation.csv", "lineage_links.csv");

    private final CsvWriter results;
    private final CsvWriter ledger;
    private final CsvWriter membership;
    private final CsvWriter reconciliation;
    private final CsvWriter lineage;
    private final int precision;

    private CsvDirectorySink(CsvWriter results, CsvWriter ledger, CsvWriter membership,
                             CsvWriter reconciliation, CsvWriter lineage, int precision) {
        this.results = results;
        this.ledger = ledger;
        this.membership = membership;
        this.reconciliation = reconciliation;
        this.lineage = lineage;
        this.precision = precision;
    }

    /** Creates the five evidence files inside {@code directory}. */
    public static CsvDirectorySink create(Path directory, AllocationSpec spec) {
        return create(directory, spec, false);
    }

    static CsvDirectorySink create(Path directory, AllocationSpec spec, boolean gzip) {
        List<CsvWriter> opened = new ArrayList<>(EVIDENCE_FILES.size());
        try {
            Files.createDirectories(directory);
            List<String> resultHeader = new ArrayList<>();
            resultHeader.add("terminal_stage");
            resultHeader.add("row_id");
            resultHeader.addAll(spec.dimensions());
            resultHeader.add("amount");
            List<List<String>> headers = ImmutableCollections.list(
                    resultHeader,
                    ImmutableCollections.list(
                            "stage", "rule", "pool", "target", "target_row_id", "pool_amount",
                            "share_amount", "driver_weight", "driver_denominator", "allocated_amount"),
                    ImmutableCollections.list("stage", "pool", "upstream_row_id", "input_amount"),
                    ImmutableCollections.list("stage", "pool", "input_amount", "output_amount", "delta", "status"),
                    ImmutableCollections.list("stage", "event", "parent_row_id", "child_row_id", "parent_amount"));
            for (int i = 0; i < EVIDENCE_FILES.size(); i++) {
                String name = EVIDENCE_FILES.get(i) + (gzip ? ".gz" : "");
                CsvWriter writer = open(directory.resolve(name), gzip);
                opened.add(writer);
                writer.withHeader(headers.get(i));
            }
            return new CsvDirectorySink(opened.get(0), opened.get(1), opened.get(2), opened.get(3), opened.get(4),
                    spec.precision());
        } catch (IOException | RuntimeException failure) {
            try {
                closeAll(opened);
            } catch (RuntimeException closing) {
                failure.addSuppressed(closing);
            }
            throw failure instanceof RuntimeException ? (RuntimeException) failure
                    : new CsvWriteException("cannot create evidence directory " + directory, failure);
        }
    }

    private static CsvWriter open(Path path, boolean gzip) throws IOException {
        OutputStream stream = Files.newOutputStream(path);
        try {
            if (gzip) {
                stream = new GZIPOutputStream(stream, 64 * 1024);
            }
            return new CsvWriter(stream, true);
        } catch (IOException | RuntimeException failure) {
            try {
                stream.close();
            } catch (IOException | RuntimeException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    @Override
    public void result(ResultLine line) {
        results.field(line.stage()).field(line.rowId());
        for (int i = 0; i < line.coord().size(); i++) {
            results.field(line.coord().memberOrEmpty(i));
        }
        results.decimal(line.amount(), precision).endRecord();
    }

    @Override
    public void ledger(LedgerLine line) {
        ledger.field(line.stage()).field(line.rule()).field(line.pool()).field(line.target()).field(line.targetRowId())
                .decimal(line.poolAmount(), precision).decimal(line.shareAmount(), precision)
                .decimal(line.driverWeight(), 6).decimal(line.driverDenominator(), 6)
                .decimal(line.allocatedAmount(), precision).endRecord();
    }

    @Override
    public void membership(MembershipLine line) {
        membership.field(line.stage()).field(line.pool()).field(line.upstreamRowId())
                .decimal(line.inputAmount(), precision).endRecord();
    }

    @Override
    public void reconciliation(ReconciliationLine line) {
        reconciliation.field(line.stage()).field(line.pool())
                .decimal(line.inputAmount(), precision).decimal(line.outputAmount(), precision)
                .decimal(line.delta(), precision).field(line.status()).endRecord();
    }

    @Override
    public void lineage(LineageLine line) {
        lineage.field(line.stage()).field(line.event()).field(line.parentRowId()).field(line.childRowId())
                .decimal(line.parentAmount(), precision).endRecord();
    }

    @Override
    public void close() {
        closeAll(ImmutableCollections.list(results, ledger, membership, reconciliation, lineage));
    }

    /**
     * Closes every file without raising, used on the failure path.
     *
     * <p>This does not make the artefacts "safe" on its own; the caller deletes the staging directory,
     * which is what actually guarantees that a failed run leaves nothing behind that could be mistaken
     * for a result.
     */
    public void abort() {
        try {
            close();
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    private static void closeAll(List<CsvWriter> writers) {
        RuntimeException failure = null;
        for (CsvWriter writer : writers) {
            try {
                writer.close();
            } catch (RuntimeException closing) {
                if (failure == null) {
                    failure = closing;
                } else {
                    failure.addSuppressed(closing);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
