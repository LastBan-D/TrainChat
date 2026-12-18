package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public final class ReleaseResponseReaderTest {
    @Test
    public void acceptsResponseExactlyAtLimitAndClosesStream() throws Exception {
        TrackingInputStream input = new TrackingInputStream("1234".getBytes(StandardCharsets.UTF_8));

        assertEquals("1234", ReleaseResponseReader.readBounded(input, 4));
        assertTrue(input.closed);
    }

    @Test
    public void rejectsTruncatedResponseThatExceedsLimitAndClosesStream() {
        TrackingInputStream input = new TrackingInputStream("12345".getBytes(StandardCharsets.UTF_8));

        assertThrows(ReleaseResponseReader.ResponseTooLargeException.class,
                () -> ReleaseResponseReader.readBounded(input, 4));
        assertTrue(input.closed);
    }

    @Test
    public void closesStreamWhenReadingFails() {
        TrackingInputStream input = new TrackingInputStream(new byte[0]) {
            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("synthetic read failure");
            }
        };

        assertThrows(IOException.class, () -> ReleaseResponseReader.readBounded(input, 4));
        assertTrue(input.closed);
    }

    private static class TrackingInputStream extends InputStream {
        private final ByteArrayInputStream delegate;
        boolean closed;

        TrackingInputStream(byte[] bytes) {
            delegate = new ByteArrayInputStream(bytes);
        }

        @Override
        public int read() {
            return delegate.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return delegate.read(buffer, offset, length);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            delegate.close();
        }
    }
}
