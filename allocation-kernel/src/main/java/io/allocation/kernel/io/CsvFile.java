package io.allocation.kernel.io;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/** Opens the CSV payload of a plain or gzip reconciliation input. */
public final class CsvFile {

    private CsvFile() {
    }

    public static boolean isGzip(Path path) {
        return path.toString().toLowerCase(Locale.ROOT).endsWith(".gz");
    }

    public static InputStream decode(Path path, InputStream source) throws IOException {
        return isGzip(path) ? new GZIPInputStream(source, 64 * 1024) : source;
    }
}
