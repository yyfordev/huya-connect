package dev.huya.connect.sdk;

/**
 * Ordered per-client delivery. Live callbacks should return quickly and may hand work to a bounded queue.
 * Replay invokes callbacks synchronously on its caller. Override the typed methods or delegate from
 * {@link #onEvent} with {@code HuyaListener.super.onEvent(event)} exactly once.
 * @see Replay
 */
public interface HuyaListener {
    /**
     * Called before the events for a frame, except when resuming partway through a frame.
     * @param frame complete inbound or outbound application message
     */
    default void onRawFrame(RawFrame frame) { }
    /**
     * Default dispatcher for typed events. Each push has one Message and at most one business event.
     * Overriding this method replaces dispatch to the typed methods unless the default is invoked.
     * @param event command, snapshot, message, business event or decode error
     */
    default void onEvent(HuyaEvent event) {
        if (event instanceof HuyaEvent.Gift gift) onGift(gift);
        else if (event instanceof HuyaEvent.Guardian guardian) onGuardian(guardian);
        else if (event instanceof HuyaEvent.SuperFan fan) onSuperFan(fan);
        else if (event instanceof HuyaEvent.Danmu danmu) onDanmu(danmu);
        else if (event instanceof HuyaEvent.Live live) onLive(live);
        else if (event instanceof HuyaEvent.Entry entry) onEntry(entry);
        else if (event instanceof HuyaEvent.DecodeError error) onDecodeError(error);
    }
    /** @param gift one observed URI 6501 gift, without automatic deduplication or recipient filtering */
    default void onGift(HuyaEvent.Gift gift) { }
    /** @param guardian guardian notice, including non-purchase entry notifications */
    default void onGuardian(HuyaEvent.Guardian guardian) { }
    /** @param fan primary display notice or supplementary evidence, distinguished by primaryNotice() */
    default void onSuperFan(HuyaEvent.SuperFan fan) { }
    /** @param danmu chat message with optional sender and text */
    default void onDanmu(HuyaEvent.Danmu danmu) { }
    /** @param live start or stop notice, distinct from the queried room snapshot */
    default void onLive(HuyaEvent.Live live) { }
    /** @param entry viewer entry notification */
    default void onEntry(HuyaEvent.Entry entry) { }
    /** @param error frame or item error with original evidence and a decoding stage */
    default void onDecodeError(HuyaEvent.DecodeError error) { }
    /**
     * Called after successful synchronous delivery. A live frame callback failure blocks this notification
     * for the failed frame and every later frame. Async consumers must advance checkpoints after durable commit.
     * @param position completed frame with index -1
     */
    default void onFrameComplete(HuyaPosition position) { }
    /** @param status immutable lifecycle transition */
    default void onStatus(HuyaStatus status) { }
    /** @param diagnostic sanitized retry information without the endpoint URL or server close text */
    default void onConnectionDiagnostic(HuyaConnectionDiagnostic diagnostic) { }
    /** @param error live failure, possibly containing sensitive details in the cause chain */
    default void onError(Throwable error) { }
}
