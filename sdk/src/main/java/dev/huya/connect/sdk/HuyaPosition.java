package dev.huya.connect.sdk;

/**
 * Within-session cursor. Persist only when the corresponding business effects have committed.
 * @param sessionId session that owns this checkpoint
 * @param rawSequence one-based raw frame number
 * @param itemIndex zero-based item index, or -1 for a completed frame
 */
public record HuyaPosition(String sessionId, long rawSequence, int itemIndex) {
    /**
     * Validates the session identifier and cursor bounds.
     * @param sessionId session that owns this checkpoint
     * @param rawSequence one-based raw frame number
     * @param itemIndex zero-based item index, or -1 for a completed frame
     */
    public HuyaPosition {
        if (sessionId == null || sessionId.isBlank() || rawSequence < 1 || itemIndex < -1)
            throw new IllegalArgumentException("Invalid recording position");
    }
    /**
     * @param frame fully processed frame
     * @return a checkpoint immediately after the entire frame
     */
    public static HuyaPosition afterFrame(RawFrame frame) {
        return new HuyaPosition(frame.sessionId(), frame.sequence(), -1);
    }
}
