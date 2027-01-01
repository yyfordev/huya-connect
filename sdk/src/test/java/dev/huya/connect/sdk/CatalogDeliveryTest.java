package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.huya.connect.sdk.BusinessTest.*;
import static dev.huya.connect.sdk.HuyaCatalogMatch.Status.*;
import static dev.huya.connect.sdk.Jce.*;
import static dev.huya.connect.sdk.RoomQueryTest.response;
import static dev.huya.connect.sdk.RoomQueryTest.vector;
import static org.junit.jupiter.api.Assertions.*;

class CatalogDeliveryTest {
    @TempDir Path dir;

    private static byte[] product(long id, String name, Long price, Integer type) {
        byte[] entry = concat(integer(0, id), string(1, name), price == null ? new byte[0] : integer(2, price),
                type == null ? new byte[0] : integer(8, type));
        return concat(string(0, "resource-" + id), integer(1, 1), blob(2, entry));
    }
    private static byte[] directory(int request, String version, byte[]... items) {
        return response(request, "getResourceInfo", concat(vector(0, concat(integer(0, 1), vector(1, items))),
                string(1, version), integer(2, 0), integer(4, 1)));
    }
    private static byte[] catalog(int request, long price, Integer type) {
        return directory(request, "version-" + price, product(5, "gift", price, type));
    }
    private static RawFrame frame(long n, String connection, byte[] payload) {
        return new RawFrame("456", "s", connection, n, Instant.EPOCH.plusSeconds(n),
                "in", "BinaryWebSocketFrame", Base64.getEncoder().encodeToString(payload));
    }
    private static HuyaListener collect(List<HuyaEvent.Gift> gifts) {
        return new HuyaListener() { @Override public void onGift(HuyaEvent.Gift gift) { gifts.add(gift); } };
    }
    private static int nextRequest(LocalWebSocket.Peer peer) throws Exception {
        var header = RoomQueryTest.header(peer.read());
        assertEquals("getResourceInfo", text(header,6,null));
        return Math.toIntExact(number(header,4,-1));
    }
    @Test void liveOrderingSurvivesBlockedBusinessCallbackUnsolicitedCatalogAndFailedRefresh() throws Exception {
        var blocked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var done = new CountDownLatch(5);
        var live = new CopyOnWriteArrayList<HuyaEvent.Gift>();
        try (var ws = new LocalWebSocket((peer,n) -> {
            RoomQueryTest.ready(peer);
            for (int i = 0; i < 5; i++) peer.read();
            peer.send(ProtocolTest.v1(6501,1,gift(5,100)));
            peer.send(catalog(101,50,1));
            peer.send(ProtocolTest.v1(6501,2,gift(5,100)));
            peer.send(catalog(987654,999,1)); // not a response to a pending request
            peer.send(ProtocolTest.v1(6501,3,gift(5,100)));
            peer.send(catalog(nextRequest(peer),100,2));
            peer.send(ProtocolTest.v1(6501,4,gift(5,200)));
            peer.send(response(nextRequest(peer),"getResourceInfo",concat(integer(2,0),integer(4,0))));
            peer.send(ProtocolTest.v1(6501,5,gift(5,200)));
            peer.consume();
        }); var client = HuyaClient.builder("456").presenterUid("123").recording(dir)
                .transport(List.of(ws.uri()),10_000,5000,30_000)
                .followerEndpoint(URI.create("http://127.0.0.1:1/unused")).listener(new HuyaListener() {
                    @Override public void onGift(HuyaEvent.Gift g) {
                        blocked.countDown();
                        try { resume.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        live.add(g); done.countDown();
                    }
                }).build()) {
            try {
                client.start().get(3,TimeUnit.SECONDS);
                assertTrue(blocked.await(3,TimeUnit.SECONDS));
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (client.metrics().giftEventsDecoded() < 3 && System.nanoTime() < limit) Thread.sleep(5);
                assertEquals(3,client.metrics().giftEventsDecoded());
                assertEquals(1,client.metrics().catalogSuccesses());
                assertTrue(client.refreshGiftCatalog().get(3,TimeUnit.SECONDS).successful());
                assertFalse(client.refreshGiftCatalog().get(3,TimeUnit.SECONDS).successful());
            } finally { resume.countDown(); }
            assertTrue(done.await(3,TimeUnit.SECONDS),ws.failures.toString());
            var stats = client.metrics();
            assertEquals(2,stats.catalogSuccesses()); assertEquals(1,stats.catalogFailures());
            assertEquals("version-100",stats.catalogVersion()); assertNotNull(stats.catalogReceivedAt());
            assertEquals(5,stats.giftMessagesReceived()); assertEquals(5,stats.giftEventsDecoded());
            assertEquals(0,stats.giftDecodeFailures()); assertNotNull(stats.lastGiftAt());
            assertEquals(stats.receivedFrames() + stats.sentFrames(),stats.recordedFrames());
            assertTrue(stats.recordedRawBytes() > stats.receivedBytes() + stats.sentBytes());
            assertTrue(ws.failures.isEmpty());
        } finally { resume.countDown(); }
        assertEquals(CATALOG_UNAVAILABLE, live.get(0).catalog().status());
        for (int i : List.of(1,2,3,4)) {
            var match = live.get(i).catalog();
            assertEquals(MATCHED, match.status());
            assertEquals(i < 3 ? 50L : 100L, match.priceRaw());
            assertTrue(match.catalogSequence() < live.get(i).raw().sequence());
            assertTrue(live.get(i).matchesCatalogPrice());
        }
        assertEquals(Recording.sha256(catalog(101,50,1)), live.get(1).catalog().catalogResponseSha256());
        var replayed = new ArrayList<HuyaEvent.Gift>();
        Replay.read(dir,collect(replayed));
        assertEquals(live,replayed);
        replayed.clear();
        Replay.readAfter(dir,live.get(1).position(),collect(replayed));
        assertEquals(live.subList(2,5),replayed);
        var json = new ObjectMapper();
        int rows = 0;
        for (String line : Files.readAllLines(dir.resolve("events.ndjson"))) {
            var row = json.readTree(line);
            if (!row.path("type").asText().equals("Gift")) continue;
            assertEquals(0,row.path("itemIndex").intValue()); assertTrue(row.has("itemIndex"));
            assertEquals(live.get(rows).message().payloadSha256(),row.at("/event/message/payloadSha256").textValue());
            assertEquals(live.get(rows++).catalog().status().name(),row.at("/event/catalog/status").asText());
        }
        assertEquals(5,rows);
    }
    @Test void oldSegmentsRebuildCatalogOnlyForSameConnectionAndNeverBackfill() throws Exception {
        try (var out = new Recording(dir,1)) {
            out.recordRaw(frame(1,"a",catalog(101,50,1)));
            out.recordRaw(frame(2,"a",batch(item(6501,1,gift(5,100)),item(6501,2,gift(6,100)))));
            out.recordRaw(frame(3,"a",catalog(102,70,null)));
            out.recordRaw(frame(4,"a",ProtocolTest.v1(6501,3,gift(5,140))));
            out.recordRaw(frame(5,"b",ProtocolTest.v1(6501,4,gift(5,140))));
            out.recordRaw(frame(6,"b",catalog(101,70,1)));
        }
        var gifts = new ArrayList<HuyaEvent.Gift>();
        assertEquals(5,Replay.readAfter(dir, HuyaPosition.afterFrame(frame(1,"a",new byte[0])),collect(gifts)));
        assertEquals(List.of(MATCHED,GIFT_NOT_FOUND,INCOMPLETE,CATALOG_UNAVAILABLE),
                gifts.stream().map(g -> g.catalog().status()).toList());
        assertEquals(HuyaValuation.Reason.GAMEPLAY_INPUT,HuyaValuation.evaluate(gifts.get(0),"123",Set.of("5")).reason());
        for (int i = 1; i < 4; i++) assertEquals(HuyaValuation.Status.PENDING, HuyaValuation.evaluate(gifts.get(i),"123").status());
        Files.delete(dir.resolve("raw-0001.ndjson"));
        assertThrows(IOException.class,()->Replay.readAfter(dir,gifts.get(0).position(),collect(gifts)));
    }
    @Test void replayExcludesGameplayInputsButKeepsTheSeparateRewardAfterResume() throws Exception {
        byte[] resources = directory(101, "winter",
                product(34253, "小财神", 6600L, 3), product(34227, "财神到", 6600L, 1),
                product(34197, "惊喜礼花", 100L, 3));
        byte[] input = concat(integer(0, 34253), integer(2, 1), integer(3, 123), integer(4, 456),
                string(20, "小财神"), integer(27, 7), integer(41, 6600));
        byte[] reward = concat(integer(0, 34227), integer(2, 1), integer(3, 123), integer(4, 456),
                string(20, "财神到"), integer(27, 8), integer(41, 6600));
        try (var out = new Recording(dir)) {
            out.recordRaw(frame(1, "a", resources));
            out.recordRaw(frame(2, "a", batch(item(6501, 10, input), item(6501, 11, reward),
                    item(6501, 12, gift(34197, 200)))));
        }
        var gifts = new ArrayList<HuyaEvent.Gift>();
        Replay.read(dir, collect(gifts));
        assertEquals(3, gifts.size());
        var excluded = new HuyaValuation(HuyaValuation.Status.EXCLUDED, null, HuyaValuation.Reason.GAMEPLAY_INPUT);
        var counted = new HuyaValuation(HuyaValuation.Status.ELIGIBLE, new BigDecimal("66.00"),
                HuyaValuation.Reason.GIFT_AMOUNT);
        assertEquals(List.of(excluded, counted, excluded),
                gifts.stream().map(g -> HuyaValuation.evaluate(g, "123")).toList());
        var first = gifts.get(0);
        assertEquals("小财神", first.giftName());
        assertTrue(first.matchesCatalogPrice());
        assertArrayEquals(input, Base64.getDecoder().decode(first.message().payloadBase64()));
        assertEquals(HuyaMessageKey.Comparison.DISTINCT, HuyaMessageKey.compare(first, gifts.get(1)));
        assertEquals(HuyaValuation.Reason.OTHER_PRESENTER, HuyaValuation.evaluate(first, "456").reason());
        gifts.clear();
        Replay.readAfter(dir, first.position(), collect(gifts));
        assertEquals(List.of(counted, excluded), gifts.stream().map(g -> HuyaValuation.evaluate(g, "123")).toList());
    }
    @Test void typeThreeIsExcludedByObservedTypeEvenWhenPriceOrAmountIsUnavailable() throws Exception {
        try (var out = new Recording(dir)) {
            out.recordRaw(frame(1, "a", directory(101, "before", product(5, "gift", null, 3))));
            out.recordRaw(frame(2, "a", batch(item(6501, 1, gift(5, 100)), item(6501, 2, gift(5, 0)),
                    item(6501, 3, concat(integer(0, 5), integer(3, 123), integer(4, 456))))));
            out.recordRaw(frame(3, "a", catalog(102, 50, 2)));
            out.recordRaw(frame(4, "a", batch(item(6501, 4, gift(5, 100)), item(6501, 5, gift(5, 0)))));
        }
        var gifts = new ArrayList<HuyaEvent.Gift>();
        Replay.read(dir, collect(gifts));
        assertEquals(5, gifts.size());
        for (var g : gifts.subList(0, 3)) {
            assertEquals(INCOMPLETE, g.catalog().status());
            assertEquals(3, g.catalog().propsTypeRaw());
            assertEquals(new HuyaValuation(HuyaValuation.Status.EXCLUDED, null, HuyaValuation.Reason.GAMEPLAY_INPUT),
                    HuyaValuation.evaluate(g, "123", Set.of("777")));
        }
        assertEquals(HuyaValuation.Reason.GIFT_AMOUNT, HuyaValuation.evaluate(gifts.get(3), "123").reason());
        assertEquals(HuyaValuation.Reason.ZERO_AMOUNT, HuyaValuation.evaluate(gifts.get(4), "123").reason());
    }
    @Test void tenComboItemsAreIndependentAndZeroIsNotReplacedByPrice() throws Exception {
        var items = new byte[13][];
        for (int i=0; i<items.length; i++) {
            long amount = i < 10 ? 125 : i == 10 ? 0 : i == 11 ? 99 : -1;
            var fields = concat(integer(0,5),string(1,""),integer(2,1),integer(3,123),integer(4,456),integer(9,i+1),
                    integer(27,i%2==0?7:8),integer(39,777),integer(41,amount));
            items[i] = item(6501, i+1, fields);
        }
        try (var out = new Recording(dir)) {
            out.recordRaw(frame(1,"a",catalog(101,125,1))); out.recordRaw(frame(2,"a",batch(items)));
        }
        var gifts = new ArrayList<HuyaEvent.Gift>();
        Replay.read(dir,collect(gifts));
        assertEquals(13, gifts.size());
        var values = gifts.stream().map(g -> HuyaValuation.evaluate(g,"123")).toList();
        assertEquals(new BigDecimal("12.50"),values.subList(0,10).stream().map(HuyaValuation::valueYuan)
                .reduce(BigDecimal.ZERO,BigDecimal::add));
        assertEquals(HuyaValuation.Reason.ZERO_AMOUNT,values.get(10).reason());
        assertEquals(HuyaValuation.Reason.PRICE_MISMATCH,values.get(11).reason());
        assertEquals(HuyaValuation.Reason.INVALID_AMOUNT,values.get(12).reason());
        assertEquals(10,gifts.subList(0,10).stream().map(HuyaEvent.Gift::businessKey).distinct().count());
    }
    @Test void decodeQualityAndContiguousAcknowledgementAreObservable() throws Exception {
        var done = new CountDownLatch(1);
        var completed = new CopyOnWriteArrayList<HuyaPosition>();
        var received = new CopyOnWriteArrayList<HuyaEvent.Gift>();
        var pushed = batch(item(6501,1,gift(1,100)),item(6501,2,new byte[]{11}),item(6501,3,string(41,"bad")),
                item(999999,4,integer(0,1)), item(1020001,5,integer(5,0)), item(1020001,6,integer(5,1)),
                item(6245,7,integer(1,123)),item(1400,8,string(3,"synthetic")));
        try (var ws = new LocalWebSocket((peer,n) -> {
            RoomQueryTest.ready(peer);
            for (int i=0;i<5;i++) peer.read();
            peer.send(pushed);
            peer.send(ProtocolTest.v1(6501, 9, concat(gift(5, 0), integer(27, 8))));
            peer.consume();
        }); var client = RoomQueryTest.builder(ws,URI.create("http://127.0.0.1:1/unused")).recording(dir)
                .listener(new HuyaListener() {
                    @Override public void onGift(HuyaEvent.Gift g) {
                        received.add(g);
                        if (received.size()==1) throw new IllegalStateException("Simulated store failure");
                        done.countDown();
                    }
                    @Override public void onFrameComplete(HuyaPosition position) { completed.add(position); }
                }).build()) {
            client.start().get(3,TimeUnit.SECONDS);
            assertTrue(done.await(4,TimeUnit.SECONDS));
            var metrics = client.metrics();
            assertEquals(4, metrics.giftMessagesReceived()); assertEquals(2,metrics.giftEventsDecoded());
            var payments = client.giftPaymentMetrics();
            assertEquals(1, payments.missingPayType().positive());
            assertEquals(1, payments.byPayType().get(8L).zero());
            assertEquals(0, payments.unexpectedCombinations());
            assertEquals(0, payments.unknownPayType().total());
            assertNull(payments.lastUnknownPayType());
            assertEquals(2, metrics.giftDecodeFailures()); assertEquals(1, metrics.businessDecodeErrors());
            assertEquals(2, metrics.decodeErrors()); assertEquals(1,metrics.unknownUriMessages());
            assertEquals(1, metrics.guardianNotices()); assertEquals(1,metrics.guardianEntries());
            assertEquals(1, metrics.superFanEvidence()); assertEquals(1,metrics.danmuEvents());
            assertTrue(metrics.checkpointBlocked()); assertEquals(1,metrics.callbackFailures());
            assertTrue(metrics.completedCallbackTasks() > 0); assertTrue(metrics.maxCallbackNanos() > 0);
        }
        var committed = completed.get(completed.size()-1);
        assertTrue(committed.rawSequence() < received.get(0).raw().sequence());
        var retry = new ArrayList<HuyaEvent.Gift>();
        Replay.readAfter(dir,committed,collect(retry));
        assertEquals(received,retry);
        var payments = new HuyaGiftPaymentMetrics.Tracker();
        Replay.readAfter(dir, committed, payments);
        assertEquals(1, payments.snapshot().missingPayType().positive());
        assertEquals(1, payments.snapshot().byPayType().get(8L).zero());
        assertEquals(HuyaValuation.Reason.ZERO_AMOUNT, HuyaValuation.evaluate(retry.get(1), "123").reason());
    }
}
