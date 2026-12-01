package io.allocation.kernel.reconcile;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.compat.TextFiles;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.coord.Utf8Order;
import io.allocation.kernel.io.CsvWriter;
import io.allocation.kernel.io.Digests;
import io.allocation.kernel.io.StreamingCsvReader;
import io.allocation.kernel.money.Decimal;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Coordinate-level reconciliation that does not hold either side in memory.
 *
 * <p>{@link Reconciler} is the honest implementation for a run: both sides fit in a map, the report is a
 * value, and the code is short enough to read in one sitting. It stops being honest at the scale this
 * class exists for. A ten-million-row export is several gigabytes of text and hundreds of megabytes of
 * keys; loading both sides at once does not fit and, if it did, the collector would spend the run proving
 * it.
 *
 * <p>So: two passes over disk, partitioned by key.
 *
 * <ol>
 *   <li>Each side is streamed once and every row is appended to one of N partition files chosen by the
 *       FNV-1a hash of its coordinate. Rows for the same coordinate always land in the same partition, so
 *       a partition is a self-contained comparison.</li>
 *   <li>Each partition is then loaded on its own, aggregated, compared and discarded. Peak memory follows
 *       the largest partition, which is roughly the input divided by N.</li>
 * </ol>
 *
 * <p>This is the same shape as the reference implementation's acceptance comparator, on purpose: the two
 * engines must agree about which rows differ, and the cheapest way to guarantee that is to make the same
 * decisions in the same order.
 *
 * <p>Totals are {@link BigInteger}. Summing ten million amounts into a {@code long} is fine until the day
 * it is not, and a reconciliation report that overflows while checking for discrepancies would be the
 * worst possible place to find out.
 *
 * <p>The difference file is published, not written in place: it appears atomically or not at all, so a
 * reader never sees half a report.
 */
public final class ShardedReconciler {

    /** Rows for the same coordinate must share a partition; thirty-two keeps each one small enough. */
    public static final int DEFAULT_SHARDS = 32;

    private static final byte SIDE_ACTUAL = 'A';
    private static final byte SIDE_REFERENCE = 'R';

    /** A longer key would not survive the partition record header, and would be a data fault anyway. */
    private static final int MAX_KEY_BYTES = 65_535;

    /** Name of the difference file inside a published report directory. */
    public static final String DIFFERENCES_FILE = "differences.csv";
    public static final String SUMMARY_FILE = "summary.json";

    private ShardedReconciler() {
    }

    // ---------------------------------------------------------------- options

    /** Comparison settings. */
    public static final class Options {
        private final int shards;
        private final long tolerance;
        private final Reconciler.DuplicatePolicy duplicates;
        private final int top;
        private final int precision;
        private final List<String> dimensions;

        public Options(
                int shards,
                long tolerance,
                Reconciler.DuplicatePolicy duplicates,
                int top,
                int precision,
                List<String> dimensions) {
            if (shards < 1 || shards > 4_096) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "shards must be 1..4096, got " + shards);
            }
            if (tolerance < 0) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "tolerance must be nonnegative");
            }
            if (top < 0) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "top must be nonnegative");
            }
            duplicates = duplicates == null ? Reconciler.DuplicatePolicy.AGGREGATE : duplicates;
            if (precision < 0 || precision > 6) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "precision must be 0..6, got " + precision);
            }
            dimensions = ImmutableCollections.listCopy(dimensions);
            if (dimensions.isEmpty()) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "at least one dimension is required");
            }
            if (dimensions.stream().distinct().count() != dimensions.size()) {
                throw new AllocationException(ErrorCode.RULE_INVALID, "dimensions must be distinct: " + dimensions);
            }
            this.shards = shards;
            this.tolerance = tolerance;
            this.duplicates = duplicates;
            this.top = top;
            this.precision = precision;
            this.dimensions = dimensions;
        }

        public int shards() {
            return shards;
        }

        public long tolerance() {
            return tolerance;
        }

        public Reconciler.DuplicatePolicy duplicates() {
            return duplicates;
        }

        public int top() {
            return top;
        }

        public int precision() {
            return precision;
        }

        public List<String> dimensions() {
            return dimensions;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Options other = (Options) object;
            return shards == other.shards
                    && tolerance == other.tolerance
                    && Objects.equals(duplicates, other.duplicates)
                    && top == other.top
                    && precision == other.precision
                    && Objects.equals(dimensions, other.dimensions);
        }

        @Override
        public int hashCode() {
            int hash = Integer.hashCode(shards);
            hash = 31 * hash + Long.hashCode(tolerance);
            hash = 31 * hash + Objects.hashCode(duplicates);
            hash = 31 * hash + Integer.hashCode(top);
            hash = 31 * hash + Integer.hashCode(precision);
            hash = 31 * hash + Objects.hashCode(dimensions);
            return hash;
        }

        @Override
        public String toString() {
            return "Options[shards=" + shards
                    + ", tolerance=" + tolerance
                    + ", duplicates=" + duplicates
                    + ", top=" + top
                    + ", precision=" + precision
                    + ", dimensions=" + dimensions + ']';
        }

        public static Options of(List<String> dimensions, int precision) {
            return new Options(DEFAULT_SHARDS, 0L, Reconciler.DuplicatePolicy.AGGREGATE, 20, precision,
                    dimensions);
        }

        public Options withShards(int value) {
            return new Options(value, tolerance, duplicates, top, precision, dimensions);
        }

        public Options withTolerance(long value) {
            return new Options(shards, value, duplicates, top, precision, dimensions);
        }

        public Options withDuplicates(Reconciler.DuplicatePolicy value) {
            return new Options(shards, tolerance, value, top, precision, dimensions);
        }

        public Options withTop(int value) {
            return new Options(shards, tolerance, duplicates, value, precision, dimensions);
        }
    }

    // ---------------------------------------------------------------- results

    /** One difference, with amounts already formatted at the rule's precision. */
    public static final class Difference {
        private final String kind;
        private final String account;
        private final String coordinate;
        private final String referenceAmount;
        private final String actualAmount;
        private final String delta;

        public Difference(
                String kind,
                String account,
                String coordinate,
                String referenceAmount,
                String actualAmount,
                String delta) {
            this.kind = kind;
            this.account = account;
            this.coordinate = coordinate;
            this.referenceAmount = referenceAmount;
            this.actualAmount = actualAmount;
            this.delta = delta;
        }

        public String kind() {
            return kind;
        }

        public String account() {
            return account;
        }

        public String coordinate() {
            return coordinate;
        }

        public String referenceAmount() {
            return referenceAmount;
        }

        public String actualAmount() {
            return actualAmount;
        }

        public String delta() {
            return delta;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Difference other = (Difference) object;
            return Objects.equals(kind, other.kind)
                    && Objects.equals(account, other.account)
                    && Objects.equals(coordinate, other.coordinate)
                    && Objects.equals(referenceAmount, other.referenceAmount)
                    && Objects.equals(actualAmount, other.actualAmount)
                    && Objects.equals(delta, other.delta);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(kind);
            hash = 31 * hash + Objects.hashCode(account);
            hash = 31 * hash + Objects.hashCode(coordinate);
            hash = 31 * hash + Objects.hashCode(referenceAmount);
            hash = 31 * hash + Objects.hashCode(actualAmount);
            hash = 31 * hash + Objects.hashCode(delta);
            return hash;
        }

        @Override
        public String toString() {
            return "Difference[kind=" + kind
                    + ", account=" + account
                    + ", coordinate=" + coordinate
                    + ", referenceAmount=" + referenceAmount
                    + ", actualAmount=" + actualAmount
                    + ", delta=" + delta + ']';
        }

    }

    /** Per-account outcome counts. */
    public static final class Account {
        private final String account;
        private final long matched;
        private final long differed;
        private final long missing;
        private final long extra;

        public Account(String account, long matched, long differed, long missing, long extra) {
            this.account = account;
            this.matched = matched;
            this.differed = differed;
            this.missing = missing;
            this.extra = extra;
        }

        public String account() {
            return account;
        }

        public long matched() {
            return matched;
        }

        public long differed() {
            return differed;
        }

        public long missing() {
            return missing;
        }

        public long extra() {
            return extra;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Account other = (Account) object;
            return Objects.equals(account, other.account)
                    && matched == other.matched
                    && differed == other.differed
                    && missing == other.missing
                    && extra == other.extra;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(account);
            hash = 31 * hash + Long.hashCode(matched);
            hash = 31 * hash + Long.hashCode(differed);
            hash = 31 * hash + Long.hashCode(missing);
            hash = 31 * hash + Long.hashCode(extra);
            return hash;
        }

        @Override
        public String toString() {
            return "Account[account=" + account
                    + ", matched=" + matched
                    + ", differed=" + differed
                    + ", missing=" + missing
                    + ", extra=" + extra + ']';
        }

        public long differences() {
            return differed + missing + extra;
        }
    }

    /**
     * What the comparison found.
     */
    public static final class Summary {
        private final String status;
        private final long matched;
        private final long differed;
        private final long missing;
        private final long extra;
        private final long actualRows;
        private final long referenceRows;
        private final long actualDuplicateRows;
        private final long referenceDuplicateRows;
        private final String actualTotal;
        private final String referenceTotal;
        private final String actualSha256;
        private final String referenceSha256;
        private final int shards;
        private final int partitionCount;
        private final List<Account> accounts;
        private final List<Difference> top;
        private final Path differences;
        private final long elapsedMillis;

        /**
         * @param top          the largest differences, ordered by magnitude then coordinate
         * @param differences  the published difference file, or {@code null} when nothing was published
         */
        public Summary(
                String status,
                long matched,
                long differed,
                long missing,
                long extra,
                long actualRows,
                long referenceRows,
                long actualDuplicateRows,
                long referenceDuplicateRows,
                String actualTotal,
                String referenceTotal,
                String actualSha256,
                String referenceSha256,
                int shards,
                int partitionCount,
                List<Account> accounts,
                List<Difference> top,
                Path differences,
                long elapsedMillis) {
            accounts = ImmutableCollections.listCopy(accounts);
            top = ImmutableCollections.listCopy(top);
            this.status = status;
            this.matched = matched;
            this.differed = differed;
            this.missing = missing;
            this.extra = extra;
            this.actualRows = actualRows;
            this.referenceRows = referenceRows;
            this.actualDuplicateRows = actualDuplicateRows;
            this.referenceDuplicateRows = referenceDuplicateRows;
            this.actualTotal = actualTotal;
            this.referenceTotal = referenceTotal;
            this.actualSha256 = actualSha256;
            this.referenceSha256 = referenceSha256;
            this.shards = shards;
            this.partitionCount = partitionCount;
            this.accounts = accounts;
            this.top = top;
            this.differences = differences;
            this.elapsedMillis = elapsedMillis;
        }

        public String status() {
            return status;
        }

        public long matched() {
            return matched;
        }

        public long differed() {
            return differed;
        }

        public long missing() {
            return missing;
        }

        public long extra() {
            return extra;
        }

        public long actualRows() {
            return actualRows;
        }

        public long referenceRows() {
            return referenceRows;
        }

        public long actualDuplicateRows() {
            return actualDuplicateRows;
        }

        public long referenceDuplicateRows() {
            return referenceDuplicateRows;
        }

        public String actualTotal() {
            return actualTotal;
        }

        public String referenceTotal() {
            return referenceTotal;
        }

        public String actualSha256() {
            return actualSha256;
        }

        public String referenceSha256() {
            return referenceSha256;
        }

        public int shards() {
            return shards;
        }

        public int partitionCount() {
            return partitionCount;
        }

        public List<Account> accounts() {
            return accounts;
        }

        public List<Difference> top() {
            return top;
        }

        public Path differences() {
            return differences;
        }

        public long elapsedMillis() {
            return elapsedMillis;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Summary other = (Summary) object;
            return Objects.equals(status, other.status)
                    && matched == other.matched
                    && differed == other.differed
                    && missing == other.missing
                    && extra == other.extra
                    && actualRows == other.actualRows
                    && referenceRows == other.referenceRows
                    && actualDuplicateRows == other.actualDuplicateRows
                    && referenceDuplicateRows == other.referenceDuplicateRows
                    && Objects.equals(actualTotal, other.actualTotal)
                    && Objects.equals(referenceTotal, other.referenceTotal)
                    && Objects.equals(actualSha256, other.actualSha256)
                    && Objects.equals(referenceSha256, other.referenceSha256)
                    && shards == other.shards
                    && partitionCount == other.partitionCount
                    && Objects.equals(accounts, other.accounts)
                    && Objects.equals(top, other.top)
                    && Objects.equals(differences, other.differences)
                    && elapsedMillis == other.elapsedMillis;
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(status);
            hash = 31 * hash + Long.hashCode(matched);
            hash = 31 * hash + Long.hashCode(differed);
            hash = 31 * hash + Long.hashCode(missing);
            hash = 31 * hash + Long.hashCode(extra);
            hash = 31 * hash + Long.hashCode(actualRows);
            hash = 31 * hash + Long.hashCode(referenceRows);
            hash = 31 * hash + Long.hashCode(actualDuplicateRows);
            hash = 31 * hash + Long.hashCode(referenceDuplicateRows);
            hash = 31 * hash + Objects.hashCode(actualTotal);
            hash = 31 * hash + Objects.hashCode(referenceTotal);
            hash = 31 * hash + Objects.hashCode(actualSha256);
            hash = 31 * hash + Objects.hashCode(referenceSha256);
            hash = 31 * hash + Integer.hashCode(shards);
            hash = 31 * hash + Integer.hashCode(partitionCount);
            hash = 31 * hash + Objects.hashCode(accounts);
            hash = 31 * hash + Objects.hashCode(top);
            hash = 31 * hash + Objects.hashCode(differences);
            hash = 31 * hash + Long.hashCode(elapsedMillis);
            return hash;
        }

        @Override
        public String toString() {
            return "Summary[status=" + status
                    + ", matched=" + matched
                    + ", differed=" + differed
                    + ", missing=" + missing
                    + ", extra=" + extra
                    + ", actualRows=" + actualRows
                    + ", referenceRows=" + referenceRows
                    + ", actualDuplicateRows=" + actualDuplicateRows
                    + ", referenceDuplicateRows=" + referenceDuplicateRows
                    + ", actualTotal=" + actualTotal
                    + ", referenceTotal=" + referenceTotal
                    + ", actualSha256=" + actualSha256
                    + ", referenceSha256=" + referenceSha256
                    + ", shards=" + shards
                    + ", partitionCount=" + partitionCount
                    + ", accounts=" + accounts
                    + ", top=" + top
                    + ", differences=" + differences
                    + ", elapsedMillis=" + elapsedMillis + ']';
        }

        public boolean matchedExactly() {
            return "MATCH".equals(status);
        }

        public long totalDifferences() {
            return differed + missing + extra;
        }

        /** The manifest published alongside the differences, or {@code null} for an in-memory result. */
        public Path summaryFile() {
            return differences == null ? null : differences.resolveSibling(SUMMARY_FILE);
        }
    }

    // ---------------------------------------------------------------- entry points

    /**
     * Compares two sources and publishes a difference report.
     *
     * @param reportDirectory created by this call; must not already exist
     */
    public static Summary compare(AmountRows actual, AmountRows reference, Options options,
                                  Path reportDirectory) throws IOException {
        return compare(actual, reference, options, reportDirectory, null);
    }

    /**
     * Publishes a service report under a directory dedicated to one run. The reference is hashed as
     * it is read, so the report key describes exactly the content used for the comparison.
     */
    public static Summary compareVersioned(AmountRows actual, CsvAmountRows reference, Options options,
                                           Path runReportsDirectory) throws IOException {
        return compare(actual, reference, options, null, runReportsDirectory.toAbsolutePath().normalize());
    }

    /**
     * Compares two sources without publishing anything.
     *
     * <p>Input shards use scratch files. Only the bounded top differences and counts are retained;
     * {@link Summary#differences()} is {@code null}.
     */
    public static Summary compare(AmountRows actual, AmountRows reference, Options options)
            throws IOException {
        return compare(actual, reference, options, null, null);
    }

    /** Convenience overload for two files. */
    public static Summary compare(Path actualCsv, Path referenceCsv, Options options, Path reportDirectory)
            throws IOException {
        return compare(new CsvAmountRows(actualCsv, options.dimensions(), options.precision()),
                new CsvAmountRows(referenceCsv, options.dimensions(), options.precision()),
                options, reportDirectory);
    }

    private static Summary compare(AmountRows actual, AmountRows reference, Options options,
                                   Path reportDirectory, Path versionedParent) throws IOException {
        long started = System.nanoTime();
        Path target = reportDirectory == null ? null : reportDirectory.toAbsolutePath().normalize();
        if (target != null && Files.exists(target)) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "report directory already exists: " + target);
        }
        Path parent = target != null ? target.getParent()
                : versionedParent != null ? versionedParent : Paths.get(System.getProperty("java.io.tmpdir"));
        if (parent == null) {
            throw new AllocationException(ErrorCode.RULE_INVALID, "report directory needs a parent: " + target);
        }
        Files.createDirectories(parent);
        Path scratch = Files.createTempDirectory(parent, ".reconcile-");
        boolean published = false;
        boolean archive = target != null || versionedParent != null;
        try {
            Side[] sides = partition(actual, reference, options, scratch, archive);
            Side actualSide = sides[0];
            Side referenceSide = sides[1];

            Path differences = archive ? scratch.resolve(DIFFERENCES_FILE) : null;
            Comparison comparison = comparePartitions(scratch, options, differences);

            if (versionedParent != null) {
                target = versionedParent.resolve("v4-" + referenceSide.sha256 + "-"
                        + ReconciliationManifest.optionsDigest(options));
            }
            Path publishedFile = target == null ? null : target.resolve(DIFFERENCES_FILE);
            Summary summary = new Summary(comparison.status(), comparison.matched, comparison.differed, comparison.missing,
                    comparison.extra, actualSide.rows, referenceSide.rows, comparison.actualDuplicates,
                    comparison.referenceDuplicates, format(actualSide.total, options.precision()),
                    format(referenceSide.total, options.precision()), actualSide.sha256, referenceSide.sha256,
                    options.shards(), options.shards(), comparison.accounts, comparison.top, publishedFile,
                    (System.nanoTime() - started) / 1_000_000L);
            if (target != null) {
                deletePartitions(scratch, options.shards());
                ReconciliationManifest.write(scratch.resolve(SUMMARY_FILE), summary, options,
                        actualSide.rowDigest, referenceSide.rowDigest, comparison.differencesSha256);
                published = publishReport(scratch, target, versionedParent != null, comparison.differencesSha256);
            }
            return summary;
        } finally {
            if (!published) {
                deleteQuietly(scratch);
            }
        }
    }

    // ---------------------------------------------------------------- pass 1

    /** Per-side totals gathered while partitioning. */
    private static final class Side {
        private final long rows;
        private final BigInteger total;
        private final String sha256;
        private final boolean rowDigest;

        private Side(long rows, BigInteger total, String sha256, boolean rowDigest) {
            this.rows = rows;
            this.total = total;
            this.sha256 = sha256;
            this.rowDigest = rowDigest;
        }

        public long rows() {
            return rows;
        }

        public BigInteger total() {
            return total;
        }

        public String sha256() {
            return sha256;
        }

        public boolean rowDigest() {
            return rowDigest;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Side other = (Side) object;
            return rows == other.rows
                    && Objects.equals(total, other.total)
                    && Objects.equals(sha256, other.sha256)
                    && rowDigest == other.rowDigest;
        }

        @Override
        public int hashCode() {
            int hash = Long.hashCode(rows);
            hash = 31 * hash + Objects.hashCode(total);
            hash = 31 * hash + Objects.hashCode(sha256);
            hash = 31 * hash + Boolean.hashCode(rowDigest);
            return hash;
        }

        @Override
        public String toString() {
            return "Side[rows=" + rows
                    + ", total=" + total
                    + ", sha256=" + sha256
                    + ", rowDigest=" + rowDigest + ']';
        }

    }

    /**
     * Streams both sides into one set of partition files.
     *
     * <p>Both sides must go through the same open writers. Opening the files twice would truncate what
     * the first pass wrote, which is exactly the bug this shape exists to prevent.
     *
     * @return the actual side's totals, then the reference side's
     */
    private static Side[] partition(AmountRows actual, AmountRows reference, Options options, Path scratch,
                                    boolean archive)
            throws IOException {
        DataOutputStream[] out = new DataOutputStream[options.shards()];
        try {
            for (int i = 0; i < out.length; i++) {
                out[i] = new DataOutputStream(new BufferedOutputStream(
                        Files.newOutputStream(scratch.resolve(partName(i))), 64 * 1024));
            }
            Side actualSide = streamSide(actual, SIDE_ACTUAL, options, out, archive);
            Side referenceSide = streamSide(reference, SIDE_REFERENCE, options, out, archive);
            return new Side[]{actualSide, referenceSide};
        } catch (PartitionWriteFailure e) {
            throw new IOException("cannot write reconciliation partition: " + e.getCause().getMessage(),
                    e.getCause());
        } finally {
            for (DataOutputStream stream : out) {
                if (stream != null) {
                    stream.close();
                }
            }
        }
    }

    private static Side streamSide(AmountRows rows, byte side, Options options, DataOutputStream[] out, boolean archive)
            throws IOException {
        long[] count = {0L};
        BigInteger[] total = {BigInteger.ZERO};
        MessageDigest rowDigest = archive && !(rows instanceof CsvAmountRows) ? Digests.sha256() : null;
        ByteBuffer rowHeader = rowDigest == null ? null : ByteBuffer.allocate(Integer.BYTES + Long.BYTES);
        rows.stream((coordinate, amount) -> {
            byte[] key = coordinate.getBytes(StandardCharsets.UTF_8);
            if (key.length > MAX_KEY_BYTES) {
                throw new AllocationException(ErrorCode.AMOUNT_OUT_OF_RANGE,
                        "coordinate longer than " + MAX_KEY_BYTES + " bytes: " + coordinate);
            }
            if (rowDigest != null) {
                rowHeader.clear();
                rowHeader.putInt(key.length).putLong(amount);
                rowDigest.update(rowHeader.array());
                rowDigest.update(key);
            }
            int shard = (int) Long.remainderUnsigned(hash(key), options.shards());
            try {
                DataOutputStream stream = out[shard];
                stream.writeByte(side);
                stream.writeShort(key.length);
                stream.write(key);
                stream.writeLong(amount);
            } catch (IOException e) {
                throw new PartitionWriteFailure(e);
            }
            count[0]++;
            total[0] = total[0].add(BigInteger.valueOf(amount));
        });
        String sourceDigest = rows.digest();
        return sourceDigest == null && rowDigest != null
                ? new Side(count[0], total[0], Digests.hex(rowDigest.digest()), true)
                : new Side(count[0], total[0], sourceDigest, false);
    }

    /** Unchecked carrier so the streaming lambda can report an I/O failure without declaring one. */
    private static final class PartitionWriteFailure extends RuntimeException {
        PartitionWriteFailure(IOException cause) {
            super(cause);
        }
    }

    private static String partName(int index) {
        return String.format("part-%04d.bin", index);
    }

    private static String diffName(int index) {
        return String.format("diff-%04d.csv", index);
    }

    /**
     * FNV-1a over the key bytes.
     *
     * <p>Chosen for the same reason the reference implementation chose it: a few instructions, no
     * allocation, distribution good enough for partitioning. It decides nothing about correctness — only
     * which partition a coordinate lands in.
     */
    private static long hash(byte[] key) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : key) {
            hash ^= (b & 0xff);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    // ---------------------------------------------------------------- pass 2

    private static final class Comparison {
        private final long matched;
        private final long differed;
        private final long missing;
        private final long extra;
        private final long actualDuplicates;
        private final long referenceDuplicates;
        private final List<Account> accounts;
        private final List<Difference> top;
        private final String differencesSha256;

        private Comparison(
                long matched,
                long differed,
                long missing,
                long extra,
                long actualDuplicates,
                long referenceDuplicates,
                List<Account> accounts,
                List<Difference> top,
                String differencesSha256) {
            this.matched = matched;
            this.differed = differed;
            this.missing = missing;
            this.extra = extra;
            this.actualDuplicates = actualDuplicates;
            this.referenceDuplicates = referenceDuplicates;
            this.accounts = accounts;
            this.top = top;
            this.differencesSha256 = differencesSha256;
        }

        public long matched() {
            return matched;
        }

        public long differed() {
            return differed;
        }

        public long missing() {
            return missing;
        }

        public long extra() {
            return extra;
        }

        public long actualDuplicates() {
            return actualDuplicates;
        }

        public long referenceDuplicates() {
            return referenceDuplicates;
        }

        public List<Account> accounts() {
            return accounts;
        }

        public List<Difference> top() {
            return top;
        }

        public String differencesSha256() {
            return differencesSha256;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            Comparison other = (Comparison) object;
            return matched == other.matched
                    && differed == other.differed
                    && missing == other.missing
                    && extra == other.extra
                    && actualDuplicates == other.actualDuplicates
                    && referenceDuplicates == other.referenceDuplicates
                    && Objects.equals(accounts, other.accounts)
                    && Objects.equals(top, other.top)
                    && Objects.equals(differencesSha256, other.differencesSha256);
        }

        @Override
        public int hashCode() {
            int hash = Long.hashCode(matched);
            hash = 31 * hash + Long.hashCode(differed);
            hash = 31 * hash + Long.hashCode(missing);
            hash = 31 * hash + Long.hashCode(extra);
            hash = 31 * hash + Long.hashCode(actualDuplicates);
            hash = 31 * hash + Long.hashCode(referenceDuplicates);
            hash = 31 * hash + Objects.hashCode(accounts);
            hash = 31 * hash + Objects.hashCode(top);
            hash = 31 * hash + Objects.hashCode(differencesSha256);
            return hash;
        }

        @Override
        public String toString() {
            return "Comparison[matched=" + matched
                    + ", differed=" + differed
                    + ", missing=" + missing
                    + ", extra=" + extra
                    + ", actualDuplicates=" + actualDuplicates
                    + ", referenceDuplicates=" + referenceDuplicates
                    + ", accounts=" + accounts
                    + ", top=" + top
                    + ", differencesSha256=" + differencesSha256 + ']';
        }

        String status() {
            return differed == 0 && missing == 0 && extra == 0 ? "MATCH" : "DIFFERENCES";
        }
    }

    private static Comparison comparePartitions(Path scratch, Options options, Path differencesFile)
            throws IOException {
        int accountIndex = options.dimensions().indexOf("account");
        BigInteger tolerance = BigInteger.valueOf(options.tolerance());
        Totals totals = new Totals();
        Top top = new Top(options.top());

        List<Path> partitionDiffs = new ArrayList<>(options.shards());
        for (int part = 0; part < options.shards(); part++) {
            Path input = scratch.resolve(partName(part));
            if (differencesFile == null) {
                comparePartition(input, options, accountIndex, tolerance, totals, top, null);
            } else {
                Path diff = scratch.resolve(diffName(part));
                partitionDiffs.add(diff);
                try (CsvWriter writer = new CsvWriter(Files.newOutputStream(diff), false)) {
                    comparePartition(input, options, accountIndex, tolerance, totals, top, writer);
                }
            }
        }
        String differencesSha256 = differencesFile == null ? null : mergeInCoordinateOrder(partitionDiffs, differencesFile);

        return new Comparison(totals.matched, totals.differed, totals.missing, totals.extra,
                totals.actualDuplicates, totals.referenceDuplicates, totals.accounts(), top.ordered(), differencesSha256);
    }

    private static void comparePartition(Path partFile, Options options, int accountIndex, BigInteger tolerance,
                                         Totals totals, Top top, CsvWriter writer) throws IOException {
        TreeMap<String, Accumulator> rows = new TreeMap<>(Utf8Order::compare);
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(partFile), 256 * 1024))) {
            while (true) {
                int side;
                try {
                    side = in.readUnsignedByte();
                } catch (EOFException end) {
                    break;
                }
                int length = in.readUnsignedShort();
                byte[] key = new byte[length];
                in.readFully(key);
                long amount = in.readLong();
                String coordinate = new String(key, StandardCharsets.UTF_8);
                rows.computeIfAbsent(coordinate, k -> new Accumulator()).add(side, amount, coordinate);
            }
        }

        for (Map.Entry<String, Accumulator> entry : rows.entrySet()) {
            String coordinate = entry.getKey();
            Accumulator accumulator = entry.getValue();
            boolean rejectActual = options.duplicates() == Reconciler.DuplicatePolicy.REJECT
                    || options.duplicates() == Reconciler.DuplicatePolicy.REJECT_ACTUAL;
            boolean rejectReference = options.duplicates() == Reconciler.DuplicatePolicy.REJECT
                    || options.duplicates() == Reconciler.DuplicatePolicy.REJECT_REFERENCE;
            if ((rejectActual && accumulator.actualRows > 1)
                    || (rejectReference && accumulator.referenceRows > 1)) {
                throw new AllocationException(ErrorCode.RULE_INVALID,
                        "duplicate coordinate rejected: actual=" + accumulator.actualRows
                                + " reference=" + accumulator.referenceRows + " key=" + coordinate);
            }
            if (accumulator.actualRows > 1) {
                totals.actualDuplicates += accumulator.actualRows - 1;
            }
            if (accumulator.referenceRows > 1) {
                totals.referenceDuplicates += accumulator.referenceRows - 1;
            }

            String account = accountOf(coordinate, accountIndex);
            long actual = accumulator.actual;
            long reference = accumulator.reference;
            BigInteger delta = actual == reference ? BigInteger.ZERO
                    : BigInteger.valueOf(actual).subtract(BigInteger.valueOf(reference));
            BigInteger magnitude = delta.abs();

            String kind;
            if (accumulator.referenceRows == 0) {
                kind = "EXTRA";
                totals.extra++;
                totals.extra(account);
            } else if (accumulator.actualRows == 0) {
                kind = "MISSING";
                totals.missing++;
                totals.missing(account);
            } else if (magnitude.compareTo(tolerance) > 0) {
                kind = "DIFFERENT";
                totals.differed++;
                totals.differed(account);
            } else {
                totals.matched++;
                totals.matched(account);
                continue;
            }

            Difference difference = new Difference(kind, account, render(coordinate, options.dimensions()),
                    Decimal.format(reference, options.precision()), Decimal.format(actual, options.precision()),
                    format(delta, options.precision()));
            if (writer != null) {
                // Carry the same key used by the shard's TreeMap through the merge.
                writer.write(coordinate, kind, difference.account(), difference.coordinate(),
                        difference.referenceAmount(), difference.actualAmount(), difference.delta());
            }
            top.offer(coordinate, magnitude, difference);
        }
    }

    /**
     * Merges per-partition difference files into one, ordered by coordinate.
     *
     * <p>A k-way merge, not a load: the point of this class is that the difference list can be larger than
     * memory too. Each input is already sorted, so a heap of cursors produces the global order.
     */
    private static String mergeInCoordinateOrder(List<Path> parts, Path out) throws IOException {
        final class Cursor {
            private final StreamingCsvReader reader;
            private final List<String> row;

            Cursor(StreamingCsvReader reader, List<String> row) {
                this.reader = reader;
                this.row = row;
            }

            public StreamingCsvReader reader() {
                return reader;
            }

            public List<String> row() {
                return row;
            }

            @Override
            public boolean equals(Object object) {
                if (this == object) {
                    return true;
                }
                if (object == null || getClass() != object.getClass()) {
                    return false;
                }
                Cursor other = (Cursor) object;
                return Objects.equals(reader, other.reader)
                        && Objects.equals(row, other.row);
            }

            @Override
            public int hashCode() {
                int hash = Objects.hashCode(reader);
                hash = 31 * hash + Objects.hashCode(row);
                return hash;
            }

            @Override
            public String toString() {
                return "Cursor[reader=" + reader
                        + ", row=" + row + ']';
            }

        }
        PriorityQueue<Cursor> heap = new PriorityQueue<>(
                (a, b) -> Utf8Order.compare(a.row().get(0), b.row().get(0)));
        List<StreamingCsvReader> readers = new ArrayList<>(parts.size());
        MessageDigest digest = Digests.sha256();
        try (OutputStream output = Files.newOutputStream(out);
             CsvWriter writer = new CsvWriter(new DigestOutputStream(output, digest), false)) {
            writer.withHeader("kind", "account", "coordinate", "reference_amount", "actual_amount",
                    "difference");
            for (Path part : parts) {
                StreamingCsvReader reader = new StreamingCsvReader(Files.newInputStream(part), 64 * 1024);
                readers.add(reader);
                List<String> record = reader.read();
                if (record != null) {
                    heap.add(new Cursor(reader, record));
                }
            }
            while (!heap.isEmpty()) {
                Cursor cursor = heap.poll();
                List<String> row = cursor.row();
                writer.write(row.subList(1, row.size()));
                List<String> next = cursor.reader().read();
                if (next == null) {
                    cursor.reader().close();
                } else {
                    heap.add(new Cursor(cursor.reader(), next));
                }
            }
        } finally {
            for (StreamingCsvReader reader : readers) {
                reader.close();
            }
        }
        return Digests.hex(digest.digest());
    }

    /** Running totals plus the per-account breakdown a controller actually asks for. */
    private static final class Totals {
        long matched;
        long differed;
        long missing;
        long extra;
        long actualDuplicates;
        long referenceDuplicates;
        private final TreeMap<String, long[]> byAccount = new TreeMap<>(Utf8Order::compare);

        /** Slot order: matched, differed, missing, extra. */
        private long[] slot(String account) {
            return byAccount.computeIfAbsent(account, k -> new long[4]);
        }

        void matched(String account) {
            slot(account)[0]++;
        }

        void differed(String account) {
            slot(account)[1]++;
        }

        void missing(String account) {
            slot(account)[2]++;
        }

        void extra(String account) {
            slot(account)[3]++;
        }

        List<Account> accounts() {
            List<Account> out = new ArrayList<>(byAccount.size());
            for (Map.Entry<String, long[]> entry : byAccount.entrySet()) {
                long[] counts = entry.getValue();
                out.add(new Account(entry.getKey(), counts[0], counts[1], counts[2], counts[3]));
            }
            return out;
        }
    }

    /**
     * The largest differences, kept in a bounded heap.
     *
     * <p>Ten million differences will not fit in a report anyone reads, and keeping them all in memory to
     * then sort and discard is the memory bug this class exists to avoid. The heap keeps {@code capacity}
     * candidates; the worst of them is evicted when a better one arrives.
     */
    private static final class Top {
        private static final class RankedDifference {
            private final String key;
            private final BigInteger magnitude;
            private final Difference difference;

            private RankedDifference(String key, BigInteger magnitude, Difference difference) {
                this.key = key;
                this.magnitude = magnitude;
                this.difference = difference;
            }

            public String key() {
                return key;
            }

            public BigInteger magnitude() {
                return magnitude;
            }

            public Difference difference() {
                return difference;
            }

            @Override
            public boolean equals(Object object) {
                if (this == object) {
                    return true;
                }
                if (object == null || getClass() != object.getClass()) {
                    return false;
                }
                RankedDifference other = (RankedDifference) object;
                return Objects.equals(key, other.key)
                        && Objects.equals(magnitude, other.magnitude)
                        && Objects.equals(difference, other.difference);
            }

            @Override
            public int hashCode() {
                int hash = Objects.hashCode(key);
                hash = 31 * hash + Objects.hashCode(magnitude);
                hash = 31 * hash + Objects.hashCode(difference);
                return hash;
            }

            @Override
            public String toString() {
                return "RankedDifference[key=" + key
                        + ", magnitude=" + magnitude
                        + ", difference=" + difference + ']';
            }

        }

        private static final Comparator<RankedDifference> BEST_FIRST = Comparator
                .comparing(RankedDifference::magnitude).reversed()
                .thenComparing(RankedDifference::key, Utf8Order::compare);

        private final int capacity;
        private final PriorityQueue<RankedDifference> heap = new PriorityQueue<>(BEST_FIRST.reversed());

        Top(int capacity) {
            this.capacity = capacity;
        }

        void offer(String key, BigInteger magnitude, Difference difference) {
            if (capacity == 0) {
                return;
            }
            RankedDifference candidate = new RankedDifference(key, magnitude, difference);
            if (heap.size() < capacity) {
                heap.add(candidate);
            } else if (BEST_FIRST.compare(candidate, heap.element()) < 0) {
                heap.poll();
                heap.add(candidate);
            }
        }

        List<Difference> ordered() {
            return heap.stream().sorted(BEST_FIRST).map(RankedDifference::difference).collect(ImmutableCollections.toImmutableList());
        }
    }

    /** Amounts for one coordinate, summed per side. */
    private static final class Accumulator {
        long actual;
        long reference;
        int actualRows;
        int referenceRows;

        void add(int side, long amount, String coordinate) {
            if (side == SIDE_ACTUAL) {
                actual = addExact(actual, amount, coordinate);
                actualRows++;
            } else if (side == SIDE_REFERENCE) {
                reference = addExact(reference, amount, coordinate);
                referenceRows++;
            } else {
                throw new AllocationException(ErrorCode.INTERNAL, "corrupt partition side " + side);
            }
        }

        private static long addExact(long left, long right, String coordinate) {
            try {
                return Math.addExact(left, right);
            } catch (ArithmeticException e) {
                // Summing the duplicate rows for one coordinate exceeded a signed 64-bit integer. Each row
                // is valid; the aggregate is not representable, and saying so beats wrapping around and
                // reporting a difference that does not exist.
                throw new AllocationException(ErrorCode.AMOUNT_OUT_OF_RANGE,
                        "duplicate rows for " + coordinate + " overflow a 64-bit amount", e);
            }
        }
    }

    // ---------------------------------------------------------------- reporting

    private static String accountOf(String coordinate, int accountIndex) {
        if (accountIndex < 0) {
            return "ALL";
        }
        return parse(coordinate).memberOrEmpty(accountIndex);
    }

    private static Coord parse(String coordinate) {
        try {
            return Coord.parse(coordinate);
        } catch (RuntimeException e) {
            throw new AllocationException(ErrorCode.INTERNAL, "malformed coordinate key: " + coordinate, e);
        }
    }

    /** Renders a key as {@code plant=P1 | account=A2}, the shape used in tickets and difference files. */
    private static String render(String coordinate, List<String> dimensions) {
        Coord coord = parse(coordinate);
        if (coord.size() != dimensions.size()) {
            throw new AllocationException(ErrorCode.INTERNAL, "coordinate " + coordinate + " has "
                    + coord.size() + " members but the comparison declares " + dimensions.size());
        }
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < dimensions.size(); i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(dimensions.get(i)).append('=').append(coord.memberOrEmpty(i));
        }
        return sb.toString();
    }

    /**
     * Formats a total or difference at the rule's precision.
     *
     * <p>Hand-written rather than delegated to {@code Decimal.format} because the value is a
     * {@link BigInteger}: the whole point of the type is that it is not a {@code long}.
     */
    static String format(BigInteger value, int precision) {
        if (precision == 0) {
            return value.toString();
        }
        BigInteger[] parts = value.abs().divideAndRemainder(BigInteger.TEN.pow(precision));
        String fraction = parts[1].toString();
        StringBuilder sb = new StringBuilder(parts[0].toString()).append('.');
        for (int i = fraction.length(); i < precision; i++) {
            sb.append('0');
        }
        sb.append(fraction);
        return value.signum() < 0 ? "-" + sb : sb.toString();
    }

    // ---------------------------------------------------------------- publishing

    private static boolean publishReport(Path scratch, Path target, boolean reusable, String differencesSha256)
            throws IOException {
        if (!reusable || !Files.exists(target)) {
            try {
                publishDirectory(scratch, target);
                return true;
            } catch (IOException failure) {
                if (!reusable || !Files.exists(target)) {
                    throw failure;
                }
                // A parallel comparison may already have published the same requested archive.
            }
        }
        Path summary = target.resolve(SUMMARY_FILE);
        Path differences = target.resolve(DIFFERENCES_FILE);
        if (!Files.isRegularFile(summary) || !Files.isRegularFile(differences)
                || !TextFiles.sameBytes(summary, scratch.resolve(SUMMARY_FILE))
                || !differencesSha256.equals(Digests.sha256Hex(differences))) {
            throw new IOException("published reconciliation report does not match its evidence: " + target);
        }
        return false;
    }

    private static void deletePartitions(Path scratch, int shards) throws IOException {
        for (int i = 0; i < shards; i++) {
            Files.deleteIfExists(scratch.resolve(partName(i)));
            Files.deleteIfExists(scratch.resolve(diffName(i)));
        }
    }

    private static void publishDirectory(Path scratch, Path target) throws IOException {
        try {
            Files.move(scratch, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(scratch, target);
        } catch (java.nio.file.FileSystemException e) {
            // Windows refuses a directory rename while another handle is open — usually an indexer or a
            // virus scanner that just saw the file appear. One short retry, then fail loudly.
            sleepQuietly();
            Files.move(scratch, target);
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(50L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteQuietly(Path directory) {
        try {
            if (!Files.exists(directory)) {
                return;
            }
            try (Stream<Path> entries = Files.list(directory)) {
                for (Path entry : entries.collect(ImmutableCollections.toImmutableList())) {
                    Files.deleteIfExists(entry);
                }
            }
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            // A temporary directory that survives is housekeeping, not a result; let the OS reclaim it.
            directory.toFile().deleteOnExit();
        }
    }

    /** Renders the largest differences as delimited text, for a ticket or a dashboard. */
    public static String toCsv(Summary summary) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("kind,account,coordinate,reference_amount,actual_amount,difference\n");
        for (Difference difference : summary.top()) {
            sb.append(difference.kind()).append(',').append(difference.account()).append(',')
                    .append(difference.coordinate()).append(',').append(difference.referenceAmount())
                    .append(',').append(difference.actualAmount()).append(',').append(difference.delta())
                    .append('\n');
        }
        return sb.toString();
    }
}
