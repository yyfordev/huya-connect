package dev.huya.connect.sdk;

import java.time.Instant;
import java.util.Base64;

/**
 * A complete application message. One frame may contain multiple push items.
 * @param roomId observed room number
 * @param sessionId SDK session identifier, or legacy when missing
 * @param connectionId connection identifier, changes on reconnect
 * @param sequence one-based sequence across both directions in the session
 * @param receivedAt UTC observation time, also used for outbound submission
 * @param direction {@code in} or {@code out}
 * @param frameType frame type used for decoding
 * @param base64 application bytes encoded without line breaks
 */
public record RawFrame(String roomId, String sessionId, String connectionId, long sequence,
                       Instant receivedAt, String direction, String frameType, String base64) {
    static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    static final int MAX_BASE64_CHARS = 4 * ((MAX_PAYLOAD_BYTES + 2) / 3);

    /**
     * @return a new byte array decoded from the original Base64 payload
     * @throws IllegalArgumentException if the payload encoding is invalid
     */
    public byte[] payload() { return Base64.getDecoder().decode(base64); }
}
