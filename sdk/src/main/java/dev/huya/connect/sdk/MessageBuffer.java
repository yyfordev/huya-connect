package dev.huya.connect.sdk;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Bounded assembly for WS fragments and streaming replay. The caller serializes access. */
final class MessageBuffer {
    private static final int CHUNK = 16 * 1024;
    private final int limit;
    private final ArrayList<byte[]> chunks = new ArrayList<>();
    private int size;
    private char pendingHigh;

    MessageBuffer(int limit) { this.limit = limit; }

    byte[] append(ByteBuffer data, boolean last) {
        int length = data.remaining();
        if (length > limit - size) throw overflow();
        if (last) {
            byte[] result = new byte[size + length];
            int offset = 0;
            for (byte[] chunk : chunks) {
                int n = Math.min(chunk.length, size - offset);
                System.arraycopy(chunk, 0, result, offset, n);
                offset += n;
            }
            data.get(result, size, length);
            clear();
            return result;
        }
        while (data.hasRemaining()) {
            int offset = size % CHUNK;
            if (offset == 0) chunks.add(new byte[Math.min(limit - size, CHUNK)]);
            byte[] chunk = chunks.get(chunks.size() - 1);
            int n = Math.min(data.remaining(), chunk.length - offset);
            data.get(chunk, offset, n);
            size += n;
        }
        return null;
    }

    byte[] appendText(CharSequence data, boolean last) {
        if (data.length() > limit - size) throw overflow();
        String text = pendingHigh == 0 ? data.toString() : pendingHigh + data.toString();
        pendingHigh = 0;
        if (!last && !text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
            pendingHigh = text.charAt(text.length() - 1);
            text = text.substring(0, text.length() - 1);
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (last && size == 0 && utf8.length <= limit) return utf8;
        return append(ByteBuffer.wrap(utf8), last);
    }
    private IllegalStateException overflow() {
        clear();
        return new IllegalStateException("WebSocket message byte limit");
    }
    int retainedBytes() {
        return chunks.stream().mapToInt(bytes -> bytes.length).sum();
    }
    void clear() {
        size = 0;
        pendingHigh = 0;
        chunks.clear();
    }
}
