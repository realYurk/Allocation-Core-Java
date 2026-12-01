package io.allocation.kernel.compat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public final class Streams {

    private Streams() {
    }

    /** Consumes the rest of the stream so a digest wrapper sees every byte. */
    public static void drain(InputStream input) throws IOException {
        byte[] buffer = new byte[8_192];
        while (input.read(buffer) != -1) {
            // The caller's stream records the bytes.
        }
    }

    public static byte[] readAtMost(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 8_192));
        byte[] buffer = new byte[Math.min(limit, 8_192)];
        int remaining = limit;
        while (remaining > 0) {
            int count = input.read(buffer, 0, Math.min(remaining, buffer.length));
            if (count < 0) {
                break;
            }
            output.write(buffer, 0, count);
            remaining -= count;
        }
        return output.toByteArray();
    }

    public static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8_192];
        for (int count; (count = input.read(buffer)) != -1;) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    public static OutputStream discardOutput() {
        return new OutputStream() {
            @Override
            public void write(int value) {
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
            }
        };
    }
}
