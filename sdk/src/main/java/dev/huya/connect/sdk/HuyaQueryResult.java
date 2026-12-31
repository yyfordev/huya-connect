package dev.huya.connect.sdk;

import java.time.Instant;

/**
 * Connection-scoped observation. Check {@link #successful()} before using the value.
 * @param <T> count, live information or gift catalog
 * @param presenterUid target presenter when resolved
 * @param connectionId owning connection when available
 * @param requestId request correlation ID, null for push updates
 * @param requestedAt request start, absent for push updates or initial state
 * @param receivedAt observation time, null without a response
 * @param outcome value availability
 * @param value typed result, null for unavailable observations
 * @param detail explanation when available
 * @param responseSha256 response or push frame digest when available
 * @param evidence original snapshot or message, absent for HTTP queries
 */
public record HuyaQueryResult<T>(String presenterUid, String connectionId, String requestId,
                                 Instant requestedAt, Instant receivedAt, Outcome outcome, T value,
                                 String detail, String responseSha256, HuyaEvent evidence) {
    /** SUCCESS includes real zero values. UNKNOWN covers unavailable state. FAILED covers request or parse errors. */
    public enum Outcome {
        /** A typed value, including a legitimate zero. */ SUCCESS,
        /** Not available, not connected or reset. */ UNKNOWN,
        /** Request, timeout or validation error. */ FAILED
    }
    /** @return true when a typed value was obtained */
    public boolean successful() { return outcome == Outcome.SUCCESS; }
}
