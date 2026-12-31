package dev.huya.connect.sdk;

import java.util.List;
import java.util.Map;

/**
 * Latest observations on the current connection. Reset on disconnect.
 * @param fanClubMembers total fan club membership
 * @param guardianCount active guardians
 * @param followerCount presenter followers
 * @param liveStatus last live query
 * @param giftCatalog result of the last catalog query
 */
public record HuyaRoomInfo(HuyaQueryResult<Long> fanClubMembers, HuyaQueryResult<Long> guardianCount,
                           HuyaQueryResult<Long> followerCount, HuyaQueryResult<LiveInfo> liveStatus,
                           HuyaQueryResult<GiftCatalog> giftCatalog) {
    /** A replay is treated as OFFLINE. Ambiguous live evidence can produce UNKNOWN. */
    public enum LiveState {
        /** Active broadcast without a replay flag. */ LIVE,
        /** Offline or replaying. */ OFFLINE,
        /** Insufficient state evidence. */ UNKNOWN
    }
    /**
     * Live observations preserve absent fields separately from zero.
     * @param state interpreted broadcast state
     * @param replay replay flag when present
     * @param liveId decimal session ID, possibly zero when offline
     * @param startTimeEpochSeconds raw start time in epoch seconds, if available
     */
    public record LiveInfo(LiveState state, Boolean replay, String liveId, Long startTimeEpochSeconds) { }
    /**
     * One entry from a complete resource response.
     * @param giftId decimal catalog identifier
     * @param iPropsType protocol product classification, null if missing
     * @param name display label, if known
     * @param priceRaw directory unit price before any conversion
     * @param fields original ordered product fields
     */
    public record GiftItem(String giftId, Integer iPropsType, String name, Long priceRaw,
                           List<Jce.Field> fields) {
        /**
         * Creates an immutable copy of the field list.
         * @param giftId decimal catalog identifier
         * @param iPropsType protocol product classification, null if missing
         * @param name display label, if known
         * @param priceRaw directory unit price before any conversion
         * @param fields original ordered product fields
         */
        public GiftItem { fields = List.copyOf(fields); }
    }
    /**
     * A full resource directory. The enclosing query carries the timestamp, digest and evidence.
     * @param gifts entries keyed by decimal gift ID
     * @param resourceVersion version returned by the service, if present
     */
    public record GiftCatalog(Map<String, GiftItem> gifts, String resourceVersion) {
        /**
         * Copies the entries into an immutable map.
         * @param gifts entries keyed by decimal gift ID
         * @param resourceVersion version returned by the service, if present
         */
        public GiftCatalog { gifts = Map.copyOf(gifts); }
    }
}
