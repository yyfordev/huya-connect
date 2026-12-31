package dev.huya.connect.sdk;

/**
 * Candidate identity across connections and sessions. Add the tenant scope at persistence time.
 * @param platform platform namespace
 * @param presenterUid actual recipient
 * @param uri push type
 * @param messageId nonzero protocol message identifier
 */
public record HuyaMessageKey(String platform, String presenterUid, long uri, String messageId) {
    /** Pairwise result. Isolate CONFLICT or UNSTABLE evidence before accounting. */
    public enum Comparison {
        /** Different stable identities. */ DISTINCT,
        /** Same identity and same payload digest. */ DUPLICATE,
        /** Same identity with different payloads. Preserve both. */ CONFLICT,
        /** Missing stable identity. */ UNSTABLE
    }

    /**
     * Compares stable identities and individual payload digests, without retaining any history.
     * @param first earlier observation
     * @param second observation to compare
     * @return DUPLICATE for the same key and digest, CONFLICT for differing digests under the same key,
     * DISTINCT for different keys, or UNSTABLE when either key is absent
     */
    public static Comparison compare(HuyaEvent.Business first, HuyaEvent.Business second) {
        HuyaMessageKey a = first.businessKey(), b = second.businessKey();
        if (a == null || b == null) return Comparison.UNSTABLE;
        if (!a.equals(b)) return Comparison.DISTINCT;
        return first.message().payloadSha256().equals(second.message().payloadSha256())
                ? Comparison.DUPLICATE : Comparison.CONFLICT;
    }
}
