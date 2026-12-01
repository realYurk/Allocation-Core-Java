package io.allocation.kernel.compat;

import java.io.IOException;
import java.io.DataInputStream;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class TextFiles {

    private TextFiles() {
    }

    public static String readString(Path path) throws IOException {
        return readString(path, StandardCharsets.UTF_8);
    }

    public static String readString(Path path, Charset charset) throws IOException {
        return charset.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString();
    }

    public static void writeString(Path path, String text) throws IOException {
        writeString(path, text, StandardCharsets.UTF_8);
    }

    public static void writeString(Path path, String text, Charset charset) throws IOException {
        try (Writer writer = Files.newBufferedWriter(path, charset)) {
            writer.write(text);
        }
    }

    /** Compares contents with fixed memory. Callers pass completed files. */
    public static boolean sameBytes(Path left, Path right) throws IOException {
        long remaining = Files.size(left);
        if (remaining != Files.size(right)) {
            return false;
        }
        byte[] leftBytes = new byte[8_192];
        byte[] rightBytes = new byte[leftBytes.length];
        try (DataInputStream a = new DataInputStream(Files.newInputStream(left));
             DataInputStream b = new DataInputStream(Files.newInputStream(right))) {
            while (remaining > 0) {
                int length = (int) Math.min(leftBytes.length, remaining);
                a.readFully(leftBytes, 0, length);
                b.readFully(rightBytes, 0, length);
                if (!Arrays.equals(leftBytes, rightBytes)) {
                    return false;
                }
                remaining -= length;
            }
            return a.read() == -1 && b.read() == -1;
        }
    }
}
