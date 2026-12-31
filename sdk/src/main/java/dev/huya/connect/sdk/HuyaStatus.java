package dev.huya.connect.sdk;

import java.time.Instant;

/**
 * Immutable snapshot of one client lifecycle.
 * @param state current lifecycle state
 * @param roomId configured room
 * @param presenterUid pinned or resolved UID, null before resolution
 * @param connectionId current connection identifier when available
 * @param changedAt time this state was entered
 * @param detail short state description
 */
public record HuyaStatus(State state, String roomId, String presenterUid, String connectionId,
                         Instant changedAt, String detail) {
    /** BACKOFF retries automatically. FAILED and CLOSED are terminal. */
    public enum State {
        /** Built but not started. */ NEW,
        /** Resolving or opening the socket. */ CONNECTING,
        /** Awaiting core registration. */ REGISTERING,
        /** Core registration succeeded. */ RUNNING,
        /** Waiting to retry. */ BACKOFF,
        /** Terminal failure. Review the cause before restarting. */ FAILED,
        /** Closed by the application. */ CLOSED
    }
}
