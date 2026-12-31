package dev.huya.connect.sdk;

import java.util.ArrayList;
import java.util.List;

/**
 * Sanitized reconnect metadata without the endpoint URL, stack trace or server reason text.
 * @param roomId observed room
 * @param presenterUid resolved UID when available
 * @param connectionId failed connection when allocated
 * @param occurredAt ISO-8601 UTC timestamp
 * @param endpointIndex zero-based endpoint number if selected
 * @param trigger failed stage or status summary
 * @param closeCode WebSocket close code, if any
 * @param causeTypes up to eight exception class names
 * @param lastResponseAgeMillis elapsed time since last protocol response or socket open, if available
 * @param lastHeartbeatReplyAgeMillis elapsed time since last heartbeat response, null before the first
 * @param retryDelayMillis scheduled backoff including jitter
 */
public record HuyaConnectionDiagnostic(String roomId, String presenterUid, String connectionId,
                                       String occurredAt, Integer endpointIndex, String trigger,
                                       Integer closeCode, List<String> causeTypes,
                                       Long lastResponseAgeMillis, Long lastHeartbeatReplyAgeMillis,
                                       long retryDelayMillis) {
    /**
     * Copies the list of exception types.
     * @param roomId observed room
     * @param presenterUid resolved UID when available
     * @param connectionId failed connection when allocated
     * @param occurredAt ISO-8601 UTC timestamp
     * @param endpointIndex zero-based endpoint number if selected
     * @param trigger failed stage or status summary
     * @param closeCode WebSocket close code, if any
     * @param causeTypes up to eight exception class names
     * @param lastResponseAgeMillis elapsed time since last protocol response or socket open, if available
     * @param lastHeartbeatReplyAgeMillis elapsed time since last heartbeat response, null before the first
     * @param retryDelayMillis scheduled backoff including jitter
     */
    public HuyaConnectionDiagnostic { causeTypes = List.copyOf(causeTypes); }

    // Throwable messages can contain connection URLs or credentials; retain only bounded class names.
    static List<String> causeTypes(Throwable error) {
        List<String> types = new ArrayList<>();
        for (int i = 0; error != null && i < 8; i++, error = error.getCause())
            types.add(error.getClass().getName());
        return types;
    }
}
