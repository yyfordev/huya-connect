package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.time.Instant;

/**
 * One historical match attached before dispatch, without retaining the entire catalog.
 * @param status whether the directory and required entry fields were available
 * @param catalogVersion original version label when present
 * @param catalogReceivedAt time of the accepted directory response
 * @param catalogResponseSha256 digest of the full response frame
 * @param catalogSequence original response frame number
 * @param priceRaw observed unit price
 * @param propsTypeRaw original product type
 */
public record HuyaCatalogMatch(Status status, String catalogVersion,
        @JsonSerialize(using = ToStringSerializer.class) Instant catalogReceivedAt,
        String catalogResponseSha256, Long catalogSequence, Long priceRaw, Integer propsTypeRaw) {
    /** MATCHED has price and type. Other states distinguish missing directory, missing gift and incomplete data. */
    public enum Status {
        /** No directory accepted on this connection. */ CATALOG_UNAVAILABLE,
        /** Product ID absent from the current catalog. */ GIFT_NOT_FOUND,
        /** Product ID, price or type incomplete. */ INCOMPLETE,
        /** A product with price and type was found. */ MATCHED
    }
    static final HuyaCatalogMatch UNAVAILABLE = new HuyaCatalogMatch(Status.CATALOG_UNAVAILABLE,
            null, null, null, null, null, null);

    record View(HuyaRoomInfo.GiftCatalog catalog, Instant receivedAt, long sequence, String sha256) {
        HuyaCatalogMatch match(Long giftId, RawFrame raw) {
            if (raw.sequence() <= sequence || raw.receivedAt().isBefore(receivedAt)) return UNAVAILABLE;
            var item = giftId == null ? null : catalog.gifts().get(giftId.toString());
            Long price = item == null ? null : item.priceRaw();
            Integer type = item == null ? null : item.iPropsType();
            Status status = giftId == null ? Status.INCOMPLETE : item == null ? Status.GIFT_NOT_FOUND
                    : price == null || price < 0 || type == null ? Status.INCOMPLETE : Status.MATCHED;
            return new HuyaCatalogMatch(status, catalog.resourceVersion(), receivedAt, sha256, sequence, price, type);
        }
    }
}
