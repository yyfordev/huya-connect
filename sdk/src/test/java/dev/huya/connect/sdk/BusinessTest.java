package dev.huya.connect.sdk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.huya.connect.sdk.Jce.*;
import static org.junit.jupiter.api.Assertions.*;

class BusinessTest {
    @TempDir Path dir;
    static byte[] item(long uri, long messageId, byte[] body) {
        return concat(head(0, 10), integer(0, uri), blob(1, body), integer(2, messageId), head(0, 11));
    }
    static byte[] batch(byte[]... items) {
        return Protocol.command(22, concat(string(0, "chat:123"), head(1, 9), integer(0, items.length), concat(items)), 0);
    }
    static byte[] gift(long id, long paid) {
        return concat(integer(0, id), string(1, ""), integer(2, 2), integer(3, 123), integer(4, -1),
                string(5, "host"), string(6, "sender"), string(7, "text"), integer(8, 2), integer(9, 10),
                integer(11, 9), string(14, "sender.png"), string(15, "host.png"), integer(18, 1),
                string(20, "gift"), integer(22, 1), integer(24, 0), integer(25, 456),
                head(31, 9), integer(0, 2), integer(0, 21), integer(0, -1),
                integer(32, 2), integer(34, 1), integer(39, 88), integer(41, paid), head(42, 9), integer(0, 0));
    }
    static <T> T only(Class<T> type, long uri, long id, byte[] body) {
        var events = Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(uri, id, body)));
        return events.stream().filter(type::isInstance).map(type::cast).findFirst().orElseThrow();
    }
    @Test void originalIndexSurvivesMalformedUnknownAndProjectionFailures() {
        var events = Protocol.decode(ProtocolTest.raw(batch(
                item(6501, 11, gift(1, 100)), item(888888, 12, integer(1, 3)),
                integer(0, 3), item(6501, 13, new byte[]{11}), item(6501, 14, string(41, "bad")),
                item(6501, 15, gift(2, 100)))));
        assertEquals(List.of(0,1,3,4,5), events.stream().filter(HuyaEvent.Message.class::isInstance)
                .map(HuyaEvent.Message.class::cast).map(HuyaEvent.Message::itemIndex).toList());
        assertEquals(List.of(2,3,4), events.stream().filter(HuyaEvent.DecodeError.class::isInstance)
                .map(HuyaEvent.DecodeError.class::cast).map(HuyaEvent.DecodeError::itemIndex).toList());
        var gifts = events.stream().filter(HuyaEvent.Gift.class::isInstance).map(HuyaEvent.Gift.class::cast).toList();
        assertEquals(List.of(0,5), gifts.stream().map(HuyaEvent.Gift::itemIndex).toList());
        assertEquals(new HuyaPosition("session", 1, 5), gifts.get(1).position());
        assertEquals(Recording.sha256(gift(2, 100)), gifts.get(1).message().payloadSha256());
    }
    @Test void preservesRolesExactNumbersAndStableKeyEvidence() {
        var g = only(HuyaEvent.Gift.class, 6501, 9, gift(5, Long.MAX_VALUE));
        assertEquals(0, g.itemIndex());
        assertEquals("123", g.roomId()); assertEquals("0", g.protocolRoomId());
        assertEquals("123", g.presenterUid()); assertEquals("456", g.homeOwnerUid());
        assertEquals("18446744073709551615", g.senderUid());
        assertEquals(List.of("21","18446744073709551615"), g.extraUids());
        assertEquals("sender.png", g.senderAvatar()); assertEquals("host.png", g.presenterAvatar());
        assertEquals("host", g.presenterName()); assertEquals("text", g.sendContent());
        assertEquals(2L, g.comboStatusRaw()); assertEquals(9L, g.comboScoreRaw());
        assertEquals(1L, g.multiSendRaw()); assertEquals(1L, g.eventTypeRaw());
        assertEquals(1L, g.businessRaw()); assertTrue(g.businessData().isEmpty());
        assertEquals(Long.MAX_VALUE, g.payTotalRaw()); assertEquals("", g.payId());
        assertEquals(Long.MAX_VALUE, g.message().fields().get("lPayTotal"));
        assertEquals(HuyaMessageKey.Comparison.DUPLICATE, HuyaMessageKey.compare(g, only(HuyaEvent.Gift.class, 6501, 9, gift(5, Long.MAX_VALUE))));
        assertEquals(HuyaMessageKey.Comparison.CONFLICT, HuyaMessageKey.compare(g, only(HuyaEvent.Gift.class, 6501, 9, gift(5, 10))));
        assertEquals(HuyaMessageKey.Comparison.DISTINCT, HuyaMessageKey.compare(g, only(HuyaEvent.Gift.class, 6501, 10, gift(5, 10))));
        var zero = only(HuyaEvent.Gift.class, 6501, 0, gift(5, 10));
        assertNull(zero.businessKey());
        assertEquals(HuyaMessageKey.Comparison.UNSTABLE, HuyaMessageKey.compare(zero,zero));
    }
    static HuyaEvent.Guardian guard(int type, int notice, int op, int days) {
        return only(HuyaEvent.Guardian.class, 1020001, 18, concat(integer(0, 123), string(1, "host"),
                integer(2, 99), integer(3, -1), string(4, "viewer"), integer(5, notice), integer(6, days),
                integer(7, 99), integer(8, 6), string(9, "a"), integer(10, 2165), integer(11, type),
                string(12, "b"), integer(13, 1234), integer(14, 9876), integer(15, 900), string(16, "guard"), integer(17, op)));
    }
    @Test void guardianValuesUseDaysAndProductOnlyNotLevelsOrCalendarMonths() {
        for (int op : List.of(1, 2)) {
            var g = guard(2, 0, op, 60);
            assertEquals("123", g.presenterUid()); assertEquals("18446744073709551615",g.guardianUid());
            assertEquals(60L,g.openDays()); assertEquals(9876L,g.endTimeRaw());
            assertEquals("a",g.guardianAvatar()); assertEquals("b",g.presenterAvatar());
            assertEquals(99L,g.levelRaw()); assertEquals(g.levelRaw(),g.previousLevelRaw());
            assertEquals(0, new BigDecimal("2628").compareTo(g.standardValueYuan()));
            assertEquals(0, new BigDecimal("900").compareTo(guard(0,0,op,90).standardValueYuan()));
            assertEquals(0, new BigDecimal("4999.5").compareTo(guard(3,0,op,15).standardValueYuan()));
            assertEquals(0, new BigDecimal("9999").compareTo(guard(3,0,op,30).standardValueYuan()));
        }
        for (var g : List.of(guard(0,1,1,30), guard(5,0,1,30), guard(0,0,1,0), guard(2,0,2,-1),
                guard(2,0,77,30), only(HuyaEvent.Guardian.class,1020001,1,integer(0,123)))) {
            assertNull(g.standardValueYuan());
        }
        assertEquals(HuyaValuation.Status.EXCLUDED, HuyaValuation.evaluate(guard(0,1,1,30),"123").status());
        assertEquals(HuyaValuation.Status.EXCLUDED, HuyaValuation.evaluate(guard(0,0,1,30),"456").status());
    }
    private static byte[] rich(String text) {
        return concat(integer(0,123), RoomQueryTest.vector(2,RoomQueryTest.vector(2,
                string(0,"viewer"),string(0,"为主播开通了"),string(0,text))),integer(6,0));
    }
    @Test void superFanPricesOnlyThePrimaryNoticeEvenWhenTheUserIdIsUnavailable() {
        var ordinary = only(HuyaEvent.SuperFan.class,2001231,51,rich("超粉"));
        var plus = only(HuyaEvent.SuperFan.class,2001231,52,rich("超粉Plus"));
        var renewal = only(HuyaEvent.SuperFan.class,10079,53,concat(head(0,10),string(0,"续费超粉"),head(0,11),integer(2,123)));
        var state = only(HuyaEvent.SuperFan.class,6245,54,concat(integer(0,12345),integer(1,123),
                head(2,10),integer(0,999),integer(3,1),head(0,11),integer(3,2)));
        assertEquals(HuyaEvent.SuperFan.Product.ORDINARY,ordinary.product());
        assertEquals(HuyaEvent.SuperFan.Product.PLUS,plus.product());
        assertNull(ordinary.userUid()); assertTrue(ordinary.primaryNotice());
        assertFalse(renewal.primaryNotice()); assertEquals(HuyaEvent.SuperFan.Hint.RENEWAL,renewal.hint());
        assertEquals("12345",state.userUid()); assertEquals(999L,state.expiresAtRaw());
        assertEquals(HuyaEvent.SuperFan.Hint.UNKNOWN,state.hint());
        assertEquals(new BigDecimal("6.00"), HuyaValuation.evaluate(ordinary, "123").valueYuan());
        assertEquals(new BigDecimal("30.00"), HuyaValuation.evaluate(plus, "123").valueYuan());
        for (var event : List.of(renewal,state)) {
            var value = HuyaValuation.evaluate(event,"123");
            assertEquals(HuyaValuation.Status.UNPRICED,value.status()); assertNull(value.valueYuan());
        }
        for (String unrelated : List.of("超粉虎粮", "超粉 Plus 礼包", "超粉 卡", "守护", "爵位")) {
            assertTrue(Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(2001231,55,rich(unrelated))))
                    .stream().noneMatch(HuyaEvent.SuperFan.class::isInstance));
        }
    }
    @Test void renewalUsesOnePrimaryNoticeRegardlessOfDisplayCopiesOrViewerUid() {
        byte[] block = RoomQueryTest.vector(2, string(2, "icon"), string(0, "viewer"),
                string(0, " 为主播续费了 "), string(0, "超级粉丝 plus"));
        byte[] body = concat(integer(0, 123), RoomQueryTest.vector(1, block), RoomQueryTest.vector(2, block, block),
                integer(6, 999));
        var events = Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(2001231, 70, body)));
        var notices = events.stream().filter(HuyaEvent.SuperFan.class::isInstance)
                .map(HuyaEvent.SuperFan.class::cast).toList();
        assertEquals(1, notices.size());
        var fan = notices.get(0);
        assertEquals("999", fan.userUid());
        assertEquals(HuyaEvent.SuperFan.Hint.RENEWAL, fan.hint());
        assertEquals(new HuyaValuation(HuyaValuation.Status.ELIGIBLE, new BigDecimal("30.00"),
                HuyaValuation.Reason.SUPER_FAN_STANDARD), HuyaValuation.evaluate(fan, "123"));
        assertEquals(HuyaMessageKey.Comparison.DUPLICATE,
                HuyaMessageKey.compare(fan, only(HuyaEvent.SuperFan.class, 2001231, 70, body)));
        assertEquals(HuyaMessageKey.Comparison.DISTINCT,
                HuyaMessageKey.compare(fan, only(HuyaEvent.SuperFan.class, 2001231, 71, body)));
        assertEquals(HuyaMessageKey.Comparison.CONFLICT,
                HuyaMessageKey.compare(fan, only(HuyaEvent.SuperFan.class, 2001231, 70, rich("超粉"))));
    }
    @Test void primaryNoticeRequiresIncomingDirectionMatchingPresenterStableKeyAndKnownProduct() {
        byte[] ordinary = rich("超粉");
        var fan = only(HuyaEvent.SuperFan.class, 2001231, 1, ordinary);
        assertEquals(HuyaValuation.Reason.OTHER_PRESENTER, HuyaValuation.evaluate(fan, "456").reason());
        assertEquals(HuyaValuation.Reason.MISSING_IDENTITY, HuyaValuation.evaluate(fan, null).reason());
        assertEquals(HuyaValuation.Reason.UNSTABLE_ID,
                HuyaValuation.evaluate(only(HuyaEvent.SuperFan.class, 2001231, 0, ordinary), "123").reason());
        var out = new RawFrame("123", "session", "connection", 2, java.time.Instant.EPOCH,
                "out", "BinaryWebSocketFrame", fan.raw().base64());
        var sent = Protocol.decode(out).stream().filter(HuyaEvent.SuperFan.class::isInstance)
                .map(HuyaEvent.SuperFan.class::cast).findFirst().orElseThrow();
        assertEquals(HuyaValuation.Reason.NOT_APPLICABLE, HuyaValuation.evaluate(sent, "123").reason());
        byte[] plus = RoomQueryTest.vector(2, string(0, "开通超粉Plus"));
        for (var body : List.of(concat(ordinary, RoomQueryTest.vector(1, plus)), rich("超粉和续费超粉Plus"),
                concat(ordinary, string(3, "{bad")))) {
            var ambiguous = only(HuyaEvent.SuperFan.class, 2001231, 2, body);
            assertEquals(new HuyaValuation(HuyaValuation.Status.PENDING, null, HuyaValuation.Reason.UNKNOWN_PRODUCT),
                    HuyaValuation.evaluate(ambiguous, "123"));
        }
        var duplicate = Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(2001231, 3, concat(ordinary, integer(0, 456)))));
        assertFalse(duplicate.stream().anyMatch(HuyaEvent.SuperFan.class::isInstance));
        assertTrue(duplicate.stream().anyMatch(HuyaEvent.DecodeError.class::isInstance));
    }
    @Test void specialInputsNeverCountEvenWithPositiveAmount() {
        for (long id : List.of(20261L,33373L,21499L,34197L,34253L,777L)) {
            var g = only(HuyaEvent.Gift.class,6501,8,gift(id,9000));
            var decision = HuyaValuation.evaluate(g,"123",Set.of("777"));
            assertEquals(HuyaValuation.Status.EXCLUDED,decision.status());
            assertEquals(HuyaValuation.Reason.GAMEPLAY_INPUT,decision.reason());
            assertNull(decision.valueYuan());
        }
    }
    @Test void conflictingFinancialFieldsKeepMessageButCannotProduceAValuedEvent() {
        var bad = Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(6501,123,concat(gift(5,100),integer(41,200)))));
        assertEquals(1,bad.stream().filter(HuyaEvent.Message.class::isInstance).count());
        assertTrue(bad.stream().noneMatch(HuyaEvent.Gift.class::isInstance));
        assertEquals(HuyaEvent.DecodeError.Stage.BUSINESS,
                assertInstanceOf(HuyaEvent.DecodeError.class,bad.get(bad.size()-1)).stage());
    }
    @Test void superFanDisplayIsNotDerivedFromNicknamesAndConflictingLabelsAreUnknown() {
        byte[] misleading = RoomQueryTest.vector(2,string(0,"开通了超粉"),string(0,"送出了"),string(0,"虎粮"));
        byte[] body = concat(integer(0,123),RoomQueryTest.vector(2,misleading));
        assertFalse(Protocol.decode(ProtocolTest.raw(ProtocolTest.v1(2001231,2,body))).stream()
                .anyMatch(HuyaEvent.SuperFan.class::isInstance));
        byte[] plus = RoomQueryTest.vector(2,string(2,"icon"),string(0,"nickname"),string(0,"为主播开通了"),string(0,"超粉Plus"));
        var fan = only(HuyaEvent.SuperFan.class,2001231,1,concat(integer(0,123),RoomQueryTest.vector(2,plus,plus)));
        assertEquals("nickname",fan.displayName());
        assertEquals("icon",fan.displayIcon());
        var conflicting = only(HuyaEvent.SuperFan.class,2001231,1,concat(rich("超粉"),string(3,"{\"barrage_name\":\"超粉Plus开通富文本曝光\"}")));
        assertEquals(HuyaEvent.SuperFan.Product.UNKNOWN,conflicting.product());
        assertEquals(HuyaValuation.Status.PENDING, HuyaValuation.evaluate(conflicting, "123").status());
    }
    @Test void fiveGiftsDispatchOnceEachAndResumeInsideTheBatch() throws Exception {
        var frame = ProtocolTest.raw(batch(item(6501,1,gift(1,10)),item(6501,2,gift(2,20)),item(6501,3,gift(3,30)),
                item(6501,4,gift(4,40)), item(6501,5,gift(5,50))));
        try (var recording = new Recording(dir)) { recording.recordRaw(frame); }
        List<HuyaEvent.Gift> seen = new ArrayList<>();
        var listener = new HuyaListener() { @Override public void onGift(HuyaEvent.Gift g) { seen.add(g); } };
        assertEquals(1,Replay.read(dir,listener)); assertEquals(5,seen.size());
        HuyaPosition checkpoint = seen.get(2).position();
        seen.clear();
        assertEquals(1,Replay.readAfter(dir,checkpoint,listener));
        assertEquals(List.of(4L,5L),seen.stream().map(HuyaEvent.Gift::giftId).toList());
        assertEquals(0,Replay.readAfter(dir,seen.get(1).position(),listener));
        assertThrows(java.io.IOException.class,()->Replay.readAfter(dir,new HuyaPosition("other",1,0),listener));
        assertThrows(java.io.IOException.class,()->Replay.readAfter(dir,new HuyaPosition("session",1,5),listener));
        assertThrows(java.io.IOException.class,()->Replay.readAfter(dir,new HuyaPosition("session",2,0),listener));
    }
    @Test void typedReplayAndEventLogDistinguishGuardValueFromFanEvidence() throws Exception {
        var frame = ProtocolTest.raw(batch(item(1020001,1,java.util.Base64.getDecoder().decode(guard(3,0,2,60).message().payloadBase64())),
                item(2001231,2,rich("超粉Plus")),item(1400,3,string(3,"hello")),
                item(8000,4,integer(0,123)),item(6110,5,integer(0,4)),item(6501,6,new byte[]{11})));
        try (var out = new Recording(dir)) {
            out.recordRaw(frame);
            for (var event : Protocol.decode(frame)) out.recordEvent(event);
        }
        List<String> calls = new ArrayList<>();
        Replay.read(dir,new HuyaListener() {
            @Override public void onGuardian(HuyaEvent.Guardian g) { calls.add(g.standardValueYuan().toPlainString()); }
            @Override public void onSuperFan(HuyaEvent.SuperFan s) { calls.add(s.product().name()); }
            @Override public void onDanmu(HuyaEvent.Danmu d) { calls.add(d.content()); }
            @Override public void onLive(HuyaEvent.Live l) { calls.add(l.live() ? "live" : "offline"); }
            @Override public void onEntry(HuyaEvent.Entry e) { calls.add("entry"); }
            @Override public void onDecodeError(HuyaEvent.DecodeError e) { calls.add(e.stage().name()); }
            @Override public void onFrameComplete(HuyaPosition position) { calls.add("frame"); }
        });
        assertEquals(List.of("19998","PLUS","hello","live","entry","PAYLOAD","frame"), calls);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String line : java.nio.file.Files.readAllLines(dir.resolve("events.ndjson"))) {
            var row = json.readTree(line);
            if ("Guardian".equals(row.path("type").textValue())) {
                assertEquals(19998,row.at("/event/standardValueYuan").asInt());
                assertEquals("RENEW",row.at("/event/operation").asText());
            }
            if ("SuperFan".equals(row.path("type").textValue())) {
                assertTrue(row.at("/event/primaryNotice").asBoolean());
                assertFalse(row.path("event").has("standardValueYuan"));
            }
        }
    }
    @Test void noIdKeepsObservationAndDoesNotUseAnotherPresentersStableKey() {
        var wire = Protocol.command(7,concat(integer(1,6501),blob(2,gift(5,100))),0);
        var missing = Protocol.decode(ProtocolTest.raw(wire)).stream().filter(HuyaEvent.Gift.class::isInstance)
                .map(HuyaEvent.Gift.class::cast).findFirst().orElseThrow();
        assertNotNull(missing.position()); assertNull(missing.message().messageId());
        assertEquals(HuyaValuation.Reason.UNSTABLE_ID,HuyaValuation.evaluate(missing,"123").reason());
        var one = only(HuyaEvent.Gift.class,6501,9,gift(5,100));
        var two = only(HuyaEvent.Gift.class,6501,9,integer(3,222));
        assertEquals(HuyaMessageKey.Comparison.DISTINCT,HuyaMessageKey.compare(one,two));
    }
}
