package dev.huya.connect.sdk;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lifetime counters and instantaneous pressure for one client. Times ending in At are ISO-8601 UTC
 * or null before the first observation. The last successful catalog metrics can outlive the connection.
 * @param receivedFrames inbound application messages
 * @param sentFrames outbound submissions, without server acknowledgement
 * @param receivedBytes inbound application bytes
 * @param sentBytes submitted bytes
 * @param messagesReceived inbound push items
 * @param unknownUriMessages pushes without a recognized mapping
 * @param danmuEvents chat projections
 * @param giftMessagesReceived observed gift pushes
 * @param giftEventsDecoded successfully projected gifts
 * @param giftDecodeFailures gift items without a successful projection
 * @param guardianNotices non-entry guardian observations
 * @param guardianEntries guardian entry observations
 * @param superFanNotices primary display notices
 * @param superFanEvidence supplemental super fan notifications
 * @param decodeErrors all decode failures
 * @param businessDecodeErrors typed projection failures
 * @param lastReceivedAt most recent inbound frame
 * @param lastProtocolAt most recent decoded inbound command
 * @param lastHeartbeatReplyAt most recent heartbeat response
 * @param lastMessageAt most recent decoded push
 * @param lastDanmuAt most recent chat projection
 * @param lastGiftAt most recent gift projection
 * @param lastGuardianAt most recent non-entry guardian notice
 * @param callbackQueueSize waiting tasks
 * @param callbackCapacity configured pending task limit
 * @param peakCallbackQueueSize largest observed queue size
 * @param callbackBytes raw payload bytes held by queued and active callbacks
 * @param callbackByteCapacity configured byte budget
 * @param peakCallbackBytes peak raw payload reservation
 * @param callbackCountOverflows queue task limit failures
 * @param callbackByteOverflows queue byte limit failures
 * @param callbackFailures listener exceptions
 * @param completedCallbackTasks finished delivery tasks
 * @param totalCallbackNanos cumulative callback processing nanoseconds
 * @param maxCallbackNanos longest task in nanoseconds
 * @param checkpointBlocked automatic frame acknowledgements stopped due to a callback failure
 * @param reconnectAttempts connection attempts after the initial attempt
 * @param disconnects interruptions after successful registration
 * @param currentDisconnectMillis time in the current interruption
 * @param totalDisconnectMillis cumulative interruption time including current interruption
 * @param lastDisconnectedAt most recent loss of a registered connection
 * @param catalogVersion version of last successful catalog
 * @param catalogReceivedAt last successful directory response
 * @param catalogResponseSha256 digest of last successful catalog frame
 * @param catalogSuccesses successful refreshes
 * @param catalogFailures failed refreshes
 * @param recordedFrames raw rows written
 * @param recordedRawBytes serialized raw file bytes
 * @param recordingFailures recording and close errors
 */
public record HuyaClientMetrics(
        long receivedFrames, long sentFrames, long receivedBytes, long sentBytes,
        long messagesReceived, long unknownUriMessages, long danmuEvents,
        long giftMessagesReceived, long giftEventsDecoded, long giftDecodeFailures,
        long guardianNotices, long guardianEntries, long superFanNotices, long superFanEvidence,
        long decodeErrors, long businessDecodeErrors,
        String lastReceivedAt, String lastProtocolAt, String lastHeartbeatReplyAt, String lastMessageAt,
        String lastDanmuAt, String lastGiftAt, String lastGuardianAt,
        int callbackQueueSize, int callbackCapacity, int peakCallbackQueueSize,
        long callbackBytes, long callbackByteCapacity, long peakCallbackBytes,
        long callbackCountOverflows, long callbackByteOverflows, long callbackFailures,
        long completedCallbackTasks, long totalCallbackNanos, long maxCallbackNanos, boolean checkpointBlocked,
        long reconnectAttempts, long disconnects, long currentDisconnectMillis, long totalDisconnectMillis,
        String lastDisconnectedAt, String catalogVersion, String catalogReceivedAt, String catalogResponseSha256,
        long catalogSuccesses, long catalogFailures, long recordedFrames, long recordedRawBytes, long recordingFailures) {

    /** Mutated under the client lock except for the independent callback thread's telemetry. */
    static final class Counters {
        final HuyaGiftPaymentMetrics.Tracker giftPayments = new HuyaGiftPaymentMetrics.Tracker();
        long received, sent, receivedBytes, sentBytes, messages, unknown, danmu;
        long giftMessages, gifts, guardians, entries, fanNotices, fanEvidence, errors, businessErrors;
        Instant lastReceived, lastProtocol, lastHeartbeat, lastMessage, lastDanmu, lastGift, lastGuardian;
        int peakQueue;
        long peakBytes, countOverflows, byteOverflows, recordingFailures;
        final AtomicLong callbackFailures = new AtomicLong();
        volatile long completed, totalNanos, maxNanos;
        volatile boolean checkpointBlocked;
        long attempts, disconnects, disconnectedNanos;
        Long disconnectedSince;
        Instant lastDisconnected;
        String catalogVersion, catalogHash;
        Instant catalogAt;
        long catalogSuccesses, catalogFailures;

        void frame(RawFrame frame, int bytes) {
            if ("in".equals(frame.direction())) {
                received++; receivedBytes += bytes; lastReceived = frame.receivedAt();
            } else { sent++; sentBytes += bytes; }
        }
        void events(List<HuyaEvent> events, Instant at) {
            for (var event : events) {
                if (event instanceof HuyaEvent.Command c) {
                    lastProtocol = at;
                    if (c.opcode() == 21) lastHeartbeat = at;
                } else if (event instanceof HuyaEvent.Message m) {
                    messages++;
                    if (m.name() == null && m.uri() != 10079) unknown++;
                    if (m.decodeError() == null) lastMessage = at;
                    if (m.uri() == 6501) giftMessages++;
                } else if (event instanceof HuyaEvent.Gift gift) {
                    gifts++; lastGift = at;
                    giftPayments.onGift(gift);
                } else if (event instanceof HuyaEvent.Danmu) {
                    danmu++; lastDanmu = at;
                } else if (event instanceof HuyaEvent.Guardian g) {
                    if (g.operation() == HuyaEvent.Guardian.Operation.ENTRY) entries++;
                    else { guardians++; lastGuardian = at; }
                } else if (event instanceof HuyaEvent.SuperFan fan) {
                    if (fan.primaryNotice()) fanNotices++; else fanEvidence++;
                } else if (event instanceof HuyaEvent.DecodeError error) {
                    errors++;
                    if (error.stage() == HuyaEvent.DecodeError.Stage.BUSINESS) businessErrors++;
                    if (error.stage() == HuyaEvent.DecodeError.Stage.ITEM && Long.valueOf(6501).equals(error.uri()))
                        giftMessages++;
                }
            }
        }
        void disconnected() {
            if (disconnectedSince != null) return;
            disconnects++;
            lastDisconnected = Instant.now();
            disconnectedSince = System.nanoTime();
        }
        void endDisconnect() {
            if (disconnectedSince != null) {
                disconnectedNanos += System.nanoTime() - disconnectedSince;
                disconnectedSince = null;
            }
        }
        void catalog(HuyaCatalogMatch.View view) {
            catalogSuccesses++;
            catalogVersion = view.catalog().resourceVersion();
            catalogAt = view.receivedAt();
            catalogHash = view.sha256();
        }
        private static String iso(Instant at) { return at == null ? null : at.toString(); }

        HuyaClientMetrics snapshot(int queue, int capacity, long bytes, long byteCapacity, Recording recording) {
            long current = disconnectedSince == null ? 0 : System.nanoTime() - disconnectedSince;
            return new HuyaClientMetrics(received, sent, receivedBytes, sentBytes, messages, unknown, danmu,
                    giftMessages, gifts, giftMessages - gifts, guardians, entries, fanNotices, fanEvidence, errors, businessErrors,
                    iso(lastReceived), iso(lastProtocol), iso(lastHeartbeat), iso(lastMessage), iso(lastDanmu), iso(lastGift), iso(lastGuardian),
                    queue, capacity, peakQueue, bytes, byteCapacity, peakBytes, countOverflows, byteOverflows,
                    callbackFailures.get(), completed, totalNanos, maxNanos, checkpointBlocked,
                    attempts, disconnects, current / 1_000_000, (current + disconnectedNanos) / 1_000_000, iso(lastDisconnected),
                    catalogVersion, iso(catalogAt), catalogHash, catalogSuccesses, catalogFailures,
                    recording == null ? 0 : recording.frames(), recording == null ? 0 : recording.rawBytes(), recordingFailures);
        }
    }
}
