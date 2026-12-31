package com.bookfriend.gateway.gateway.sse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Splits an SSE byte stream into raw events (each including its terminating blank line) without
 * decoding or normalising the bytes, so events can be relayed verbatim.
 */
public final class SseEventReader {

    private static final int BUFFER_SIZE = 8192;
    private static final int MAX_EVENT_BYTES = 1024 * 1024;

    private final InputStream in;
    private final byte[] buffer = new byte[BUFFER_SIZE];
    private int position;
    private int limit;

    public SseEventReader(InputStream in) {
        this.in = in;
    }

    /** Returns the next raw event, or {@code null} at end of stream. */
    public byte[] next() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        int prev1 = -1;
        int prev2 = -1;
        int prev3 = -1;
        int current;
        while ((current = readByte()) != -1) {
            if (out.size() >= MAX_EVENT_BYTES) {
                throw new IOException("SSE event exceeds " + MAX_EVENT_BYTES + " bytes");
            }
            out.write(current);
            boolean boundary = (current == '\n' && prev1 == '\n')
                    || (current == '\n' && prev1 == '\r' && prev2 == '\n' && prev3 == '\r')
                    || (current == '\r' && prev1 == '\r');
            prev3 = prev2;
            prev2 = prev1;
            prev1 = current;
            if (boundary) {
                return out.toByteArray();
            }
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    private int readByte() throws IOException {
        if (position >= limit) {
            limit = in.read(buffer, 0, buffer.length);
            position = 0;
            if (limit <= 0) {
                return -1;
            }
        }
        return buffer[position++] & 0xFF;
    }
}
