package io.allocation.kernel.io;

import io.allocation.kernel.money.Decimal;
import io.allocation.kernel.text.Text;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/**
 * RFC 4180 writer matching the reference dialect byte for byte.
 *
 * <p>Quoting rule: a field is quoted when it contains a comma, a quote, CR or LF, when its first code
 * point is whitespace, or when it is the literal {@code \.} (a PostgreSQL end-of-data marker that
 * <em>must</em> not appear unquoted in a copy stream). Everything else is written raw. Quotes inside a
 * quoted field are doubled.
 *
 * <p>Records are terminated with {@code \n}, not the platform separator: output must be identical on
 * Windows and Linux or the evidence hashes will not match across environments.
 */
public final class CsvWriter implements Closeable {

    private static final byte COMMA = ',';
    private static final byte QUOTE = '"';
    private static final byte LF = '\n';

    private final OutputStreamWriter out;
    private final StringBuilder line = new StringBuilder(256);
    private final char[] characters = new char[4096];
    private boolean hasFields;

    /** Creates a writer, optionally emitting a UTF-8 byte-order mark first. */
    public CsvWriter(OutputStream out, boolean withBom) {
        this.out = new OutputStreamWriter(new BufferedOutputStream(out, 1 << 16), StandardCharsets.UTF_8);
        if (withBom) {
            try {
                this.out.write('\uFEFF');
            } catch (IOException e) {
                throw new CsvWriteException("cannot write BOM", e);
            }
        }
    }

    /** Writes the header row, then returns this writer. */
    public CsvWriter withHeader(java.util.List<String> header) {
        write(header);
        return this;
    }

    /** Writes the header row, then returns this writer. */
    public CsvWriter withHeader(String... header) {
        write(header);
        return this;
    }

    /** Writes one record. */
    public void write(String... fields) {
        resetRecord();
        for (String value : fields) {
            field(value);
        }
        endRecord();
    }

    /** Writes one record. */
    public void write(java.util.List<String> fields) {
        resetRecord();
        for (int i = 0; i < fields.size(); i++) {
            field(fields.get(i));
        }
        endRecord();
    }

    /** Appends a text field to the current record. */
    public CsvWriter field(String value) {
        separateField();
        appendField(line, value);
        return this;
    }

    /** Appends a fixed-point decimal field to the current record. */
    public CsvWriter decimal(long units, int scale) {
        separateField();
        Decimal.appendTo(line, units, scale);
        return this;
    }

    /** Emits the current record and clears its fields. */
    public void endRecord() {
        line.append('\n');
        try {
            for (int offset = 0; offset < line.length();) {
                int count = Math.min(characters.length, line.length() - offset);
                line.getChars(offset, offset + count, characters, 0);
                out.write(characters, 0, count);
                offset += count;
            }
        } catch (IOException e) {
            throw new CsvWriteException("cannot write CSV record", e);
        } finally {
            resetRecord();
        }
    }

    private void separateField() {
        if (hasFields) {
            line.append(',');
        }
        hasFields = true;
    }

    private void resetRecord() {
        line.setLength(0);
        hasFields = false;
    }

    /** True when the field must be quoted under the reference dialect. */
    public static boolean needsQuotes(String field) {
        if (field.isEmpty()) {
            return false;
        }
        if (field.equals("\\.")) {
            return true;
        }
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c == COMMA || c == QUOTE || c == '\r' || c == '\n') {
                return true;
            }
        }
        return Text.isSpace(field.codePointAt(0));
    }

    private static void appendField(StringBuilder out, String field) {
        if (!needsQuotes(field)) {
            out.append(field);
            return;
        }
        out.append('"');
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c == '"') {
                out.append("\"\"");
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /** Flushes buffered bytes without closing the underlying stream. */
    public void flush() {
        try {
            out.flush();
        } catch (IOException e) {
            throw new CsvWriteException("cannot flush CSV output", e);
        }
    }

    @Override
    public void close() {
        try {
            out.flush();
            out.close();
        } catch (IOException e) {
            throw new CsvWriteException("cannot close CSV output", e);
        }
    }
}
