package dev.huya.connect.sdk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.huya.connect.sdk.BusinessTest.batch;
import static dev.huya.connect.sdk.BusinessTest.item;
import static dev.huya.connect.sdk.BusinessTest.only;
import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;
import static dev.huya.connect.sdk.HuyaValuation.evaluate;
import static dev.huya.connect.sdk.Jce.*;
import static dev.huya.connect.sdk.RoomQueryTest.vector;
import static org.junit.jupiter.api.Assertions.*;

class AiGiftTest {
    private static byte[] extension(int type, byte[] data) {
        return concat(integer(0, type), blob(1, data));
    }

    private static byte[] identity(String id) {
        return extension(15, concat(string(1, id), integer(2, 0)));
    }

    private static byte[] effect(String id, long price) {
        return extension(16, concat(integer(4, 12), integer(5, 0), integer(6, price), string(7, id)));
    }

    private static byte[] gift(long id, long count, long total, byte[]... extensions) {
        return concat(integer(0, id), integer(2, count), integer(3, 123), integer(4, 456),
                string(20, "AI"), integer(24, 0), integer(41, total), vector(42, extensions));
    }

    @Test void pricesOneBroadcastOnceUsingItsOwnUnitPriceAndCount() {
        var gift = only(HuyaEvent.Gift.class, 6501, 1,
                gift(30059201, 5, 26000, identity("30059201"), effect("30059201", 5200)));
        assertEquals(HuyaCatalogMatch.Status.CATALOG_UNAVAILABLE, gift.catalog().status());
        assertNull(gift.matchesCatalogPrice());
        assertEquals(new HuyaAiGift("30059201", 5200, 12L, 0L), gift.aiGift());
        assertEquals("0", gift.protocolRoomId());
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("260.00"), AI_GIFT_AMOUNT), evaluate(gift, "123"));
        assertEquals(2, gift.businessData().size());
        assertEquals(OTHER_PRESENTER, evaluate(gift, "789").reason());
        assertEquals(GAMEPLAY_INPUT, evaluate(gift, "123", Set.of("30059201")).reason());
    }

    @Test void aiBroadcastsUseTheSameAmountRuleForEveryPaymentCode() {
        for (long code : List.of(0L, 2L, 7L, 8L, 10L, 11L, 777L)) {
            byte[] paid = gift(5, 5, 26000, identity("5"), effect("5", 5200));
            byte[] free = gift(5, 5, 0, identity("5"), effect("5", 5200));
            var g = only(HuyaEvent.Gift.class, 6501, 1, concat(paid, integer(27, code)));
            assertEquals(code, g.payTypeRaw());
            assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("260.00"), AI_GIFT_AMOUNT), evaluate(g, "123"));
            var zero = only(HuyaEvent.Gift.class, 6501, 2, concat(free, integer(27, code)));
            assertEquals(new HuyaValuation(EXCLUDED, null, ZERO_AMOUNT), evaluate(zero, "123"));
        }
    }

    @Test void usesVariablePricesAndRequiresBothIdsWithoutRelyingOnNamesOrIdRanges() {
        var g = only(HuyaEvent.Gift.class, 6501, 1, gift(5, 2, 26280, effect("5", 13140),
                extension(9, new byte[]{11}), identity("5")));
        assertEquals(new BigDecimal("262.80"), evaluate(g, "123").valueYuan());
        for (var body : List.of(gift(30059201, 1, 5200), gift(5, 1, 5200, effect("5", 5200)),
                gift(5, 1, 5200, identity("5")), gift(5, 1, 5200, identity("6"), effect("5", 5200)),
                gift(5, 1, 5200, identity("5"), effect("6", 5200)),
                gift(5, 1, 5200, identity("6"), effect("6", 5200)))) {
            var invalid = only(HuyaEvent.Gift.class, 6501, 1, body);
            assertNull(invalid.aiGift());
            assertEquals(PENDING, evaluate(invalid, "123").status());
            assertNull(evaluate(invalid, "123").valueYuan());
        }
    }

    @Test void ambiguousOrMalformedExtensionsStayUnpricedAndPreserveTheOriginalGift() {
        byte[] id = identity("5"), price = effect("5", 5200);
        for (byte[] body : List.of(
                gift(5, 1, 5200, id, price, id), gift(5, 1, 5200, id, price, price),
                gift(5, 1, 5200, concat(id, integer(0, 15)), price),
                gift(5, 1, 5200, id, concat(price, blob(1, new byte[0]))),
                gift(5, 1, 5200, id, extension(16, new byte[]{11})),
                gift(5, 1, 5200, id, concat(integer(0, 16), string(1, "wrong"))),
                gift(5, 1, 5200, extension(15, concat(string(1, "5"), string(1, "5"))), price),
                gift(5, 1, 5200, extension(15, integer(1, 5)), price),
                gift(5, 1, 5200, id, extension(16, concat(integer(6, 5200), integer(6, 1), string(7, "5")))),
                gift(5, 1, 5200, id, extension(16, concat(string(6, "5200"), string(7, "5")))),
                gift(5, 1, 5200, id, extension(16, string(7, "5"))),
                gift(5, 1, 5200, id, effect("5", 0)), gift(5, 1, 5200, id, effect("5", -1)))) {
            var g = only(HuyaEvent.Gift.class, 6501, 9, body);
            assertNull(g.aiGift());
            assertEquals(new HuyaValuation(PENDING, null, INVALID_AI_EVIDENCE), evaluate(g, "123"));
            assertArrayEquals(body, Base64.getDecoder().decode(g.message().payloadBase64()));
        }
    }

    @Test void excludesInputsAndRequiresStableIdentityAndExactPositiveAmounts() {
        byte[] id = identity("5"), price = effect("5", 5200);
        byte[] good = gift(5, 1, 5200, id, price);
        assertEquals(UNSTABLE_ID, evaluate(only(HuyaEvent.Gift.class, 6501, 0, good), "123").reason());
        var noSender = concat(integer(0, 5), integer(2, 1), integer(3, 123), integer(41, 5200), vector(42, id, price));
        assertEquals(MISSING_IDENTITY, evaluate(only(HuyaEvent.Gift.class, 6501, 1, noSender), "123").reason());
        for (String input : List.of("20261", "33373")) {
            var g = only(HuyaEvent.Gift.class, 6501, 1,
                    gift(Long.parseLong(input), 1, 5200, identity(input), effect(input, 5200)));
            assertEquals(GAMEPLAY_INPUT, evaluate(g, "123").reason());
        }
        for (var body : List.of(gift(5, 0, 5200, id, price), gift(5, -1, 5200, id, price),
                gift(5, 5, 5200, id, price), gift(5, (1L << 62) + 1, 4, id, effect("5", 4)))) {
            var g = only(HuyaEvent.Gift.class, 6501, 5, body);
            assertNotNull(g.aiGift());
            assertEquals(new HuyaValuation(PENDING, null, PRICE_MISMATCH), evaluate(g, "123"));
        }
        assertEquals(ZERO_AMOUNT, evaluate(only(HuyaEvent.Gift.class, 6501, 1, gift(5, 1, 0, id, price)), "123").reason());
        assertEquals(INVALID_AMOUNT, evaluate(only(HuyaEvent.Gift.class, 6501, 1, gift(5, 1, -1, id, price)), "123").reason());
    }

    private static HuyaEvent.Gift withCatalog(Integer type, long catalogPrice, long aiPrice) {
        return withCatalog(type, catalogPrice, identity("5"), effect("5", aiPrice));
    }

    private static HuyaEvent.Gift withCatalog(Integer type, long catalogPrice, byte[]... extensions) {
        var entry = new HuyaRoomInfo.GiftItem("5", type, "gift", catalogPrice, List.of());
        var view = new HuyaCatalogMatch.View(new HuyaRoomInfo.GiftCatalog(Map.of("5", entry), "v1"),
                Instant.EPOCH, 0, "catalog");
        byte[] bytes = ProtocolTest.v1(6501, 1, gift(5, 1, 5200, extensions));
        return Protocol.decode(ProtocolTest.raw(bytes), bytes, view).stream().filter(HuyaEvent.Gift.class::isInstance)
                .map(HuyaEvent.Gift.class::cast).findFirst().orElseThrow();
    }

    @Test void aiExtensionsNeverOverrideCatalogRestrictionsOrPriceConflicts() {
        var excluded = new HuyaValuation(EXCLUDED, null, GAMEPLAY_INPUT);
        assertEquals(excluded, evaluate(withCatalog(3, 5200, 5200), "123"));
        assertEquals(excluded, evaluate(withCatalog(3, 5200, identity("5"), effect("6", 5200)), "123"));
        assertEquals(new HuyaValuation(PENDING, null, UNKNOWN_PRODUCT), evaluate(withCatalog(4, 5200, 5200), "123"));
        assertEquals(CATALOG_PENDING, evaluate(withCatalog(null, 5200, 5200), "123").reason());
        assertEquals(PRICE_MISMATCH, evaluate(withCatalog(1, 100, 5200), "123").reason());
        assertEquals(PRICE_MISMATCH, evaluate(withCatalog(2, 5200, 100), "123").reason());
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("52.00"), AI_GIFT_AMOUNT),
                evaluate(withCatalog(1, 5200, 5200), "123"));
        var conflict = withCatalog(1, 5200, identity("5"), effect("6", 5200));
        assertEquals(INVALID_AI_EVIDENCE, evaluate(conflict, "123").reason());
    }

    @Test void ordinaryCatalogGiftsIgnoreUnrelatedEffectsAndUnknownBusinessData() {
        var ordinary = withCatalog(2, 5200, extension(61, new byte[]{11}), effect("5", 100));
        assertNull(ordinary.aiGift());
        assertTrue(ordinary.matchesCatalogPrice());
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("52.00"), GIFT_AMOUNT), evaluate(ordinary, "123"));
    }

    @Test void replaysWithPointInTimeCatalogAndResumesAfterBadExtension(@TempDir Path dir) throws Exception {
        var catalog = RoomQueryTest.response(101, "getResourceInfo", RoomQueryTest.catalog());
        byte[] ai = gift(5, 1, 5200, identity("5"), effect("5", 5200));
        var bytes = batch(item(6501, 8, gift(5, 1, 5200, identity("5"), extension(16, new byte[]{11}))),
                item(6501, 9, ai), item(6501, 9, ai));
        var frame = new RawFrame("123", "session", "connection", 2, Instant.EPOCH.plusSeconds(1),
                "in", "BinaryWebSocketFrame", Base64.getEncoder().encodeToString(bytes));
        try (var rec = new Recording(dir)) {
            rec.recordRaw(ProtocolTest.raw(catalog));
            rec.recordRaw(frame);
            for (var event : Protocol.decode(frame)) rec.recordEvent(event);
        }
        List<HuyaEvent.Gift> received = new ArrayList<>();
        var listener = new HuyaListener() {
            @Override public void onGift(HuyaEvent.Gift g) { received.add(g); }
            @Override public void onDecodeError(HuyaEvent.DecodeError error) { fail(error.reason()); }
        };
        Replay.read(dir, listener);
        assertEquals(3, received.size());
        assertEquals(INVALID_AI_EVIDENCE, evaluate(received.get(0), "123").reason());
        var valid = received.get(1);
        assertEquals(HuyaCatalogMatch.Status.GIFT_NOT_FOUND, valid.catalog().status());
        assertEquals(new BigDecimal("52.00"), evaluate(valid, "123").valueYuan());
        assertEquals(HuyaMessageKey.Comparison.DUPLICATE, HuyaMessageKey.compare(valid, received.get(2)));
        received.clear();
        Replay.readAfter(dir, valid.position(), listener);
        assertEquals(1, received.size());
        assertEquals(2, received.get(0).itemIndex());
        assertEquals(valid.aiGift(), received.get(0).aiGift());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        int gifts = 0;
        for (String line : Files.readAllLines(dir.resolve("events.ndjson"))) {
            var row = json.readTree(line);
            if (!row.path("type").asText().equals("Gift")) continue;
            if (gifts++ == 0) assertFalse(row.path("event").has("aiGift"));
            else assertEquals(5200, row.at("/event/aiGift/priceRaw").asInt());
        }
        assertEquals(3, gifts);
    }
}
