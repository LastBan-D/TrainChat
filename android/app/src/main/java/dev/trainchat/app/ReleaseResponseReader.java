package dev.trainchat.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Reads a bounded HTTP response and always closes the input stream. */
final class ReleaseResponseReader {
    private ReleaseResponseReader() {}

    static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException() {
            super("release response exceeds the configured limit");
        }
    }

    static String readBounded(InputStream stream, int maxBytes) throws IOException {
        if (maxBytes < 0 || maxBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid response size limit");
        }
        try (InputStream input = stream;
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(chunk, 0, Math.min(chunk.length, maxBytes + 1 - total))) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new ResponseTooLargeException();
                }
                output.write(chunk, 0, read);
            }
            return output.toString("UTF-8");
        }
    }
}
