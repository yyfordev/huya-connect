package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;
import static dev.huya.connect.sdk.HuyaValuation.evaluate;
import static dev.huya.connect.sdk.BusinessTest.batch;
import static dev.huya.connect.sdk.BusinessTest.item;
import static dev.huya.connect.sdk.Jce.*;
import static org.junit.jupiter.api.Assertions.*;

class GiftPaymentTest {
    private static final List<Long> CODES = Arrays.asList(0L, 2L, 7L, 8L, 10L, 11L, 999L, -1L, null);

    private static byte[] optional(int tag, Long value) {
        return value == null ? new byte[0] : integer(tag, value);
    }

    private static HuyaEvent.Gift gift(long id, long sender, Long code, Long total, long count, long price, int type) {
        byte[] body = concat(integer(0, 4), integer(2, count), integer(3, 123), integer(4, sender),
                integer(8, 999), integer(9, 36), string(20, "虎粮"), optional(27, code), integer(39, 100),
                optional(41, total));
        byte[] wire = ProtocolTest.v1(6501, id, body);
        var item = new HuyaRoomInfo.GiftItem("4", type, "虎粮", price, List.of());
        var view = new HuyaCatalogMatch.View(new HuyaRoomInfo.GiftCatalog(Map.of("4", item), "test"),
                Instant.EPOCH, 0, "digest");
        return Protocol.decode(ProtocolTest.raw(wire), wire, view).stream().filter(HuyaEvent.Gift.class::isInstance)
                .map(HuyaEvent.Gift.class::cast).findFirst().orElseThrow();
    }

    @Test void sameProductCanBeFreeOrPaidRegardlessOfPaymentCode() {
        for (Long code : CODES) {
            var paid = gift(1, 456, code, 100L, 10, 10, 1);
            assertEquals(code, paid.payTypeRaw());
            assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("1.00"), GIFT_AMOUNT), evaluate(paid, "123"));
            assertEquals(GAMEPLAY_INPUT, evaluate(paid, "123", Set.of("4")).reason());
            var free = gift(2, 456, code, 0L, 10, 10, 1);
            assertFalse(free.matchesCatalogPrice());
            assertEquals(new HuyaValuation(EXCLUDED, null, ZERO_AMOUNT), evaluate(free, "123"));
        }
    }

    @Test void explicitZeroNeedsNoPriceOrPayerAndGameplayStillTakesPrecedence() {
        var free = new HuyaValuation(EXCLUDED, null, ZERO_AMOUNT);
        assertEquals(free, evaluate(gift(0, 456, 8L, 0L, 1, 10, 1), "123"));
        assertEquals(free, evaluate(gift(1, 0, null, 0L, 1, 10, 1), "123"));
        var partial = BusinessTest.only(HuyaEvent.Gift.class, 6501, 0, concat(integer(3, 123), integer(41, 0)));
        assertEquals(free, evaluate(partial, "123"));
        assertEquals(OTHER_PRESENTER, evaluate(partial, "456").reason());
        assertEquals(GAMEPLAY_INPUT, evaluate(gift(0, 0, 0L, 0L, 1, 10, 3), "123").reason());
        assertEquals(GAMEPLAY_INPUT, evaluate(gift(1, 456, 11L, 100L, 10, 10, 3), "123").reason());
    }

    @Test void uncertainAmountsAndMissingIdentityStayPendingForEverySource() {
        for (Long code : CODES) {
            for (Long amount : Arrays.asList(null, -1L)) {
                assertEquals(new HuyaValuation(PENDING, null, INVALID_AMOUNT),
                        evaluate(gift(1, 456, code, amount, 1, 10, 1), "123"));
            }
            for (var bad : List.of(gift(1, 456, code, 11L, 1, 10, 2), gift(1, 456, code, 10L, 0, 10, 1),
                    gift(1, 456, code, 100L, 1, 0, 1), gift(1, 456, code, 4L, (1L << 62) + 1, 4, 1))) {
                assertEquals(new HuyaValuation(PENDING, null, PRICE_MISMATCH), evaluate(bad, "123"));
            }
            assertEquals(UNSTABLE_ID, evaluate(gift(0, 456, code, 10L, 1, 10, 1), "123").reason());
            assertEquals(MISSING_IDENTITY, evaluate(gift(1, 0, code, 10L, 1, 10, 1), "123").reason());
        }
    }

    @Test void preservesEveryCentOfLargeAmountsWithoutMultiplyingByQuantityAgain() {
        var g = gift(1, 456, 11L, Long.MAX_VALUE, 7, Long.MAX_VALUE / 7, 2);
        assertEquals(new BigDecimal("92233720368547758.07"), evaluate(g, "123").valueYuan());
        assertEquals(new BigDecimal("0.01"), evaluate(gift(2, 456, 10L, 1L, 1, 1, 1), "123").valueYuan());
    }

    @Test void groupsAmountsWithoutUsingThePaymentCodeToPriceThem() throws Exception {
        var tracker = new HuyaGiftPaymentMetrics.Tracker();
        for (Long code : CODES) {
            for (Long total : Arrays.asList(100L, 0L, null, -1L)) {
                tracker.onGift(gift(1, 456, code, total, 10, 10, 1));
            }
        }
        var snapshot = tracker.snapshot();
        var single = new HuyaGiftPaymentMetrics.Counts(1, 1, 1, 1);
        assertEquals(Set.of(0L, 2L, 7L, 8L, 10L, 11L), snapshot.byPayType().keySet());
        for (var counts : snapshot.byPayType().values()) assertEquals(single, counts);
        assertEquals(single, snapshot.missingPayType());
        assertEquals(new HuyaGiftPaymentMetrics.Counts(2, 2, 2, 2), snapshot.unknownPayType());
        assertEquals(-1L, snapshot.lastUnknownPayType());
        assertEquals(5, snapshot.unexpectedCombinations());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.byPayType().clear());
        tracker.onGift(gift(2, 456, 8L, 0L, 10, 10, 1));
        tracker.onGift(gift(3, 456, Long.MAX_VALUE, 100L, 10, 10, 1));
        assertEquals(4, snapshot.byPayType().get(8L).total());
        assertEquals(5, tracker.snapshot().byPayType().get(8L).total());
        assertEquals(6, tracker.snapshot().byPayType().size());
        assertEquals(Long.MAX_VALUE, tracker.snapshot().lastUnknownPayType());
        var json = new ObjectMapper().valueToTree(snapshot);
        assertEquals(1, json.at("/byPayType/8/zero").asLong());
        assertFalse(json.toString().contains("sender"));
    }

    @Test void replayCountsOnlyInboundTypedGiftsEvenWhenTheAmountIsZero(@TempDir Path dir) throws Exception {
        byte[] common = concat(integer(0, 4), integer(2, 10), integer(3, 123), integer(4, 456), integer(39, 99));
        byte[] bytes = batch(item(6501, 1, concat(common, integer(27, 8), integer(41, 0))),
                item(6501, 2, concat(common, integer(27, 8), integer(41, 100))),
                item(6501, 3, concat(common, integer(27, 12), integer(41, 100))),
                item(6501, 4, concat(common, integer(41, 100))),
                item(6501, 5, new byte[]{11}), item(1400, 6, string(3, "hello")));
        var frame = ProtocolTest.raw(bytes);
        try (var recording = new Recording(dir)) {
            recording.recordRaw(frame);
            recording.recordRaw(new RawFrame(frame.roomId(), frame.sessionId(), frame.connectionId(), 2,
                    frame.receivedAt(), "out", frame.frameType(), frame.base64()));
        }
        var tracker = new HuyaGiftPaymentMetrics.Tracker();
        assertEquals(2, Replay.read(dir, tracker));
        var snapshot = tracker.snapshot();
        assertEquals(new HuyaGiftPaymentMetrics.Counts(1, 1, 0, 0), snapshot.byPayType().get(8L));
        assertEquals(1, snapshot.missingPayType().positive());
        assertEquals(1, snapshot.unknownPayType().positive());
        assertEquals(12L, snapshot.lastUnknownPayType());
        assertEquals(0, snapshot.unexpectedCombinations());
    }
}
