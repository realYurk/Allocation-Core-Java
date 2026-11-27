package io.allocation.kernel.io;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class CsvWriterTest {
    @Test
    void writesIncrementalFieldsAndWholeRecordsInTheSameDialect() {
        var bytes = new ByteArrayOutputStream();
        try (var writer = new CsvWriter(bytes, true)) {
            writer.field("").field("needs,\"quotes\"").decimal(-1, 2).endRecord();
            writer.write(List.of(" space", "\\.", ""));
            writer.write("plain", "line\nbreak");
        }
        String expected = "\uFEFF,\"needs,\"\"quotes\"\"\",-0.01\n"
                + "\" space\",\"\\.\",\nplain,\"line\nbreak\"\n";
        assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), bytes.toByteArray());
    }

    @Test
    void preservesUtf8WhenASupplementaryCharacterStraddlesTheBuffer() {
        String value = "x".repeat(4095) + "😀" + Character.toString((char) 0xD800);
        var bytes = new ByteArrayOutputStream();
        try (var writer = new CsvWriter(bytes, false)) {
            writer.field(value).decimal(Long.MIN_VALUE, 6).endRecord();
        }
        String expected = value + ",-9223372036854.775808\n";
        assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), bytes.toByteArray());
    }
}
