package dev.huya.connect.sdk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import static dev.huya.connect.sdk.BusinessTest.batch;
import static dev.huya.connect.sdk.BusinessTest.item;
import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;
import static dev.huya.connect.sdk.Jce.*;
import static org.junit.jupiter.api.Assertions.*;

class GiftComboTest {
    private static final String TARGET = "123";
    private static final long PRICE = 10;
    private final HuyaGiftComboTracker tracker = new HuyaGiftComboTracker(256);

    private static byte[] body(long giftId, long presenter, long sender, long seq,
                               long group, long size, long count, long amount) {
        return concat(integer(0, giftId), string(1, "payment-" + group), integer(2, count),
                integer(3, presenter), integer(4, sender), integer(8, size), integer(9, group),
                integer(27, group % 2 == 0 ? 10 : 7), integer(39, seq), integer(41, amount));
    }

    private static RawFrame frame(byte[] wire, String room, long sequence) {
        return new RawFrame(room, "test", "conn-" + sequence, sequence, Instant.ofEpochSecond(sequence),
                "in", "BinaryWebSocketFrame", Base64.getEncoder().encodeToString(wire));
    }

    private static HuyaEvent.Gift decoded(byte[] body, long id, long giftId, long price, int type, String room) {
        var wire = ProtocolTest.v1(6501, id, body);
        var info = new HuyaRoomInfo.GiftItem(Long.toString(giftId), type, "item", price, List.of());
        var catalog = new HuyaRoomInfo.GiftCatalog(Map.of(Long.toString(giftId), info), "test");
        var view = new HuyaCatalogMatch.View(catalog, Instant.EPOCH, 0, "digest");
        return Protocol.decode(frame(wire, room, Math.max(1, id)), wire, view).stream()
                .filter(HuyaEvent.Gift.class::isInstance).map(HuyaEvent.Gift.class::cast).findFirst().orElseThrow();
    }

    private static HuyaEvent.Gift gift(long id, long seq, long group, long size) {
        return decoded(body(4, 123, 456, seq, group, size, size, PRICE * size), id, 4, PRICE, 1, "room");
    }

    private static HuyaEvent.Gift free(long id, long seq, long group, long size) {
        return decoded(body(4, 123, 456, seq, group, size, size, 0), id, 4, PRICE, 1, "room");
    }

    private HuyaGiftComboTracker.Result take(HuyaEvent.Gift gift) {
        return tracker.accept(gift, TARGET);
    }

    @Test void knownGameplayInputsNeverRestoreMoneyEvenIfCatalogTypeChanges() {
        for (long id : List.of(21499L, 34197L, 34253L)) {
            var input = decoded(body(id, 123, 456, 1, 3, 1, 1, PRICE), id, id, PRICE, 1, "room");
            var result = take(input);
            assertEquals(3, result.quantityDelta());
            assertEquals(GAMEPLAY_INPUT, result.valuation().reason());
            assertEquals(0, result.valueDeltaYuan().signum());
        }
        var reward = decoded(body(23667, 123, 456, 1, 1, 1, 1, PRICE), 50, 23667, PRICE, 1, "room");
        assertEquals(new BigDecimal("0.10"), take(reward).valueDeltaYuan());
    }

    @Test void restoresAllNinePaidGapPatternsWithoutCreatingPayments() {
        // Anonymized group numbers and group sizes from 485503, 2027-01-01 00:05–00:11.
        int[][] groups = {
                {1,2,3,4,5,7,8,9,10,11,12,13,15,16,19,20,21,24,25,26},
                {1,2,3,4,6,9}, {1,3}, {2,3,6}, {1,2,4,5,6,9,10}, {1,4,5,6},
                {1,2,3,5,6,7}, {2,3,5,6}, {1,3}
        };
        int[] gaps = {6,3,1,2,30,2,1,1,1};
        long seq = 0, id = 0, total = 0, observed = 0, leading = 0;
        BigDecimal confirmed = BigDecimal.ZERO, merged = BigDecimal.ZERO;
        BigDecimal prefix = BigDecimal.ZERO, internal = BigDecimal.ZERO;
        for (int i = 0; i < groups.length; i++) {
            ++seq;
            long size = i == 4 ? 10 : 1;
            HuyaGiftComboTracker.Snapshot last = null;
            for (int group : groups[i]) {
                var gift = gift(++id, seq, group, size);
                var result = take(gift);
                total += result.quantityDelta();
                assertEquals(HuyaValuation.evaluate(gift, TARGET), result.valuation());
                confirmed = confirmed.add(result.valuation().valueYuan());
                merged = merged.add(result.valueDeltaYuan());
                last = result.combo();
            }
            assertNotNull(last);
            assertEquals(gaps[i], last.internalMissingQuantity());
            assertEquals(last.totalQuantity(), last.observedQuantity() + last.internalMissingQuantity()
                    + last.leadingMissingQuantity());
            assertEquals(BigDecimal.valueOf(last.totalQuantity() * PRICE, 2), last.totalValueYuan());
            prefix = prefix.add(last.leadingGapValueYuan());
            internal = internal.add(last.internalGapValueYuan());
            leading += last.leadingMissingQuantity();
            observed += last.observedQuantity();
        }
        assertEquals(54, id);
        assertEquals(117, observed);
        assertEquals(166, total);
        assertEquals(2, leading);
        assertEquals(new BigDecimal("11.70"), confirmed);
        assertEquals(new BigDecimal("4.70"), internal);
        assertEquals(new BigDecimal("0.20"), prefix);
        assertEquals(new BigDecimal("16.60"), merged);
    }

    @Test void usesHighWaterAndAcceptsLatePaymentOnlyOnce() {
        var one = take(gift(1, 10, 1, 10));
        assertEquals(10, one.quantityDelta());
        var three = take(gift(2, 10, 3, 10));
        assertEquals(20, three.quantityDelta());
        assertEquals(new BigDecimal("1.00"), three.valuation().valueYuan());
        assertEquals(new BigDecimal("2.00"), three.valueDeltaYuan());
        assertEquals(new BigDecimal("1.00"), three.combo().estimatedGapValueYuan());
        var late = gift(3, 10, 2, 10);
        var fill = take(late);
        assertTrue(fill.backfill());
        assertEquals(0, fill.quantityDelta());
        assertEquals(new BigDecimal("1.00"), fill.valuation().valueYuan());
        assertEquals(new BigDecimal("0.00"), fill.valueDeltaYuan());
        assertEquals(new BigDecimal("3.00"), fill.combo().totalValueYuan());
        assertEquals(3, fill.combo().maxGroup());
        assertEquals(0, fill.combo().internalMissingQuantity());
        assertNull(fill.combo().estimatedGapValueYuan());
        assertEquals(DUPLICATE, take(late).valuation().reason());
        assertEquals(DUPLICATE, take(gift(4, 10, 2, 10)).valuation().reason());
        assertEquals(10, take(gift(5, 10, 4, 10)).quantityDelta());
        assertEquals(4, tracker.size());
    }

    @Test void leadingGroupsUseTheirFirstObservedRightEndpoint() {
        var tail = take(gift(1, 88, 7, 2));
        assertEquals(14, tail.quantityDelta());
        assertEquals(12, tail.combo().leadingMissingQuantity());
        assertEquals(0, tail.combo().internalMissingQuantity());
        assertEquals(new BigDecimal("1.20"), tail.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("1.40"), tail.valueDeltaYuan());
        var prior = take(gift(2, 88, 3, 2));
        assertEquals(0, prior.quantityDelta());
        assertEquals(4, prior.combo().leadingMissingQuantity());
        assertEquals(6, prior.combo().internalMissingQuantity());
        assertEquals(new BigDecimal("1.00"), prior.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("0.40"), prior.combo().leadingGapValueYuan());
        assertEquals(new BigDecimal("0.60"), prior.combo().internalGapValueYuan());
        assertEquals(new BigDecimal("0.00"), prior.valueDeltaYuan());
        assertEquals(12, tail.combo().leadingMissingQuantity());
    }

    @Test void restoresCrystalQuantityButExcludesEveryInput() {
        long quantity = 0;
        for (int group = 1; group <= 33; group++) {
            if (group >= 2 && group <= 4) continue;
            var crystal = decoded(body(23097, 123, 456, 99, group, 1, 1, 100),
                    group, 23097, 100, 3, "1995");
            var result = take(crystal);
            quantity += result.quantityDelta();
            assertEquals(group == 5 ? 4 : 1, result.quantityDelta());
            assertEquals(GAMEPLAY_INPUT, result.valuation().reason());
            assertNull(result.valuation().valueYuan());
            assertEquals(0, result.valueDeltaYuan().signum());
            assertEquals(0, result.combo().totalValueYuan().signum());
            assertNull(result.combo().estimatedGapValueYuan());
        }
        assertEquals(30, tracker.size());
        assertEquals(33, quantity);
        var configured = tracker.accept(gift(40, 99, 1, 1), TARGET, Set.of("4"));
        assertEquals(GAMEPLAY_INPUT, configured.valuation().reason());
    }

    @Test void eachGapUsesItsOwnRightEndpointEvenWhenPricesChange() {
        take(gift(1, 88, 1, 1));
        assertNotNull(take(gift(2, 88, 4, 1)).combo().estimatedGapValueYuan());
        var fill = take(free(3, 88, 2, 1));
        assertTrue(fill.backfill());
        assertEquals(ZERO_AMOUNT, fill.valuation().reason());
        assertEquals(new BigDecimal("0.10"), fill.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("0.10"), take(gift(4, 88, 5, 1)).combo().estimatedGapValueYuan());

        take(gift(5, 89, 1, 1));
        var repriced = take(decoded(body(4, 123, 456, 89, 3, 1, 1, 90), 6, 4, 90, 1, "room"));
        assertEquals(new BigDecimal("0.90"), repriced.valuation().valueYuan());
        assertEquals(new BigDecimal("0.90"), repriced.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("1.80"), repriced.valueDeltaYuan());
    }

    @Test void mergesWithTheNextReceivedGroupInsteadOfTheLastSeenPaymentMode() {
        take(free(1, 91, 9, 1));
        var eleven = take(gift(2, 91, 11, 1));
        assertEquals(new BigDecimal("0.10"), eleven.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("0.20"), eleven.valueDeltaYuan());
        var fourteen = take(free(3, 91, 14, 1));
        assertEquals(new BigDecimal("0.00"), fourteen.valueDeltaYuan());
        assertEquals(new BigDecimal("0.10"), fourteen.combo().estimatedGapValueYuan());
        var correction = take(free(4, 91, 10, 1));
        assertTrue(correction.backfill());
        assertEquals(new BigDecimal("-0.10"), correction.valueDeltaYuan());
        assertNull(correction.combo().estimatedGapValueYuan());
    }

    @Test void mergesOnlyWithinRunsOfTheSamePaymentKind() {
        // M52: free 1..9, paid 10..11. M63: free 1..10, paid 11..15.
        // A valid shortened M63 must still have an endpoint for the free group 10.
        for (int lastFree : List.of(9, 10)) {
            int lastPaid = lastFree == 9 ? 11 : 15;
            var feed = new HuyaGiftComboTracker(2);
            assertEquals(0, feed.accept(free(1, 12, lastFree, 1), TARGET).valueDeltaYuan().signum());
            var end = feed.accept(gift(2, 12, lastPaid, 1), TARGET);
            assertEquals(lastPaid, end.combo().totalQuantity());
            assertEquals(new BigDecimal(lastFree == 9 ? "0.20" : "0.50"), end.combo().totalValueYuan());
        }
    }

    @Test void lateFreeGroupReversesOnlyTwoOfFourProvisionalPaidGroups() {
        // M65: groups 32, 36, 34 in receive order. Group 35 remains covered by 36.
        take(free(1, 65, 32, 1));
        var next = take(gift(2, 65, 36, 1));
        assertEquals(new BigDecimal("0.40"), next.valueDeltaYuan());
        var late = take(free(3, 65, 34, 1));
        assertEquals(0, late.quantityDelta());
        assertEquals(new BigDecimal("-0.20"), late.valueDeltaYuan());
        assertEquals(new BigDecimal("0.10"), late.combo().observedValueYuan());
        assertEquals(new BigDecimal("0.10"), late.combo().internalGapValueYuan());
        assertEquals(new BigDecimal("0.20"), late.combo().totalValueYuan());
    }

    @Test void paidPrefixAndLateFreeGroupSplitOnlyTheIntervalOnTheirLeft() {
        // 1..6 paid, 7..9 free, 10..12 paid. Late group 4 makes 1..4 free.
        var first = take(gift(1, 23, 6, 10));
        assertEquals(new BigDecimal("6.00"), first.valueDeltaYuan());
        assertEquals(new BigDecimal("5.00"), first.combo().leadingGapValueYuan());
        take(free(2, 23, 9, 10));
        var last = take(gift(3, 23, 12, 10));
        assertEquals(new BigDecimal("3.00"), last.valueDeltaYuan());
        assertEquals(new BigDecimal("9.00"), last.combo().totalValueYuan());
        var fill = take(free(4, 23, 4, 10));
        assertEquals(new BigDecimal("-4.00"), fill.valueDeltaYuan());
        assertEquals(new BigDecimal("0.00"), fill.combo().leadingGapValueYuan());
        assertEquals(new BigDecimal("3.00"), fill.combo().internalGapValueYuan());
        assertEquals(new BigDecimal("2.00"), fill.combo().observedValueYuan());
        assertEquals(new BigDecimal("5.00"), fill.combo().totalValueYuan());
        assertEquals(0, fill.quantityDelta());
        assertEquals(0, take(free(4, 23, 4, 10)).valueDeltaYuan().signum());
        assertEquals(0, take(gift(4, 23, 5, 10)).valueDeltaYuan().signum());
    }

    @Test void insertingPaidIntoFreeAddsItsSpanAndLeavesOtherHolesIntact() {
        take(free(1, 20, 2, 2));
        take(free(2, 20, 8, 2));
        var late = take(gift(3, 20, 5, 2));
        assertTrue(late.backfill());
        assertEquals(new BigDecimal("0.60"), late.valueDeltaYuan());
        assertEquals(new BigDecimal("0.40"), late.combo().internalGapValueYuan());
        var paid = take(gift(4, 20, 10, 2));
        assertEquals(new BigDecimal("0.40"), paid.valueDeltaYuan());
        assertEquals(new BigDecimal("1.00"), paid.combo().totalValueYuan());
    }

    @Test void unpricedIntervalsDoNotDisableIndependentlyVerifiedGaps() {
        var noId = concat(integer(0, 4), integer(2, 2), integer(3, 123), integer(4, 456),
                integer(8, 2), integer(9, 4), integer(39, 1), integer(41, 20));
        var a = take(decoded(noId, 1, 4, PRICE, 1, "room"));
        assertEquals(6, a.combo().unpricedGapQuantity());
        assertEquals(new BigDecimal("0.20"), a.valueDeltaYuan());
        var b = take(gift(2, 1, 7, 2));
        assertEquals(6, b.combo().unpricedGapQuantity());
        assertEquals(new BigDecimal("0.40"), b.combo().estimatedGapValueYuan());
        assertEquals(new BigDecimal("0.80"), b.combo().totalValueYuan());
        var c = take(free(3, 1, 3, 2));
        assertEquals(0, c.combo().unpricedGapQuantity());
        assertEquals(new BigDecimal("0.80"), c.combo().totalValueYuan());
        assertEquals(new BigDecimal("0.00"), c.valueDeltaYuan());
    }

    @Test void noPaymentReferenceOrOnlyAiEvidenceCannotPriceAnAbsentGroup() {
        for (int group : List.of(1, 3)) {
            byte[] noPayId = concat(integer(0, 4), integer(2, 1), integer(3, 123), integer(4, 456),
                    integer(8, 1), integer(9, group), integer(39, 1), integer(41, 10));
            var result = take(decoded(noPayId, group, 4, PRICE, 1, "room"));
            assertEquals(ELIGIBLE, result.valuation().status());
            assertNull(result.combo().estimatedGapValueYuan());

            byte[] ai = concat(body(4567, 123, 456, 11, group, 1, 1, 99),
                    RoomQueryTest.vector(42,
                            concat(integer(0, 15), blob(1, string(1, "4567"))),
                            concat(integer(0, 16), blob(1, concat(integer(6, 99), string(7, "4567"))))));
            var award = take(BusinessTest.only(HuyaEvent.Gift.class, 6501, 50 + group, ai));
            assertEquals(AI_GIFT_AMOUNT, award.valuation().reason());
            assertEquals(new BigDecimal("0.99"), award.valuation().valueYuan());
            assertNull(award.combo().estimatedGapValueYuan());
        }
    }

    @Test void isolatesRoomRecipientSenderGiftAndSequenceAcrossConnections() {
        take(gift(1, 15, 1, 1));
        var two = take(gift(2, 15, 2, 1));
        assertEquals(1, two.quantityDelta());
        assertEquals(new HuyaGiftComboTracker.Key("room", TARGET, "456", 4L, "15"), two.combo().key());
        var same = body(4, 123, 456, 15, 2, 1, 1, 10);
        assertEquals(2, take(decoded(same, 3, 4, PRICE, 1, "otherRoom")).quantityDelta());
        var other = decoded(body(4, 111, 456, 15, 2, 1, 1, 10), 2, 4, PRICE, 1, "room");
        assertEquals(OTHER_PRESENTER, take(other).valuation().reason());
        assertEquals(2, tracker.accept(other, "111").quantityDelta());
        assertEquals(2, take(decoded(body(4, 123, 222, 15, 2, 1, 1, 10), 4, 4, PRICE, 1, "room")).quantityDelta());
        assertEquals(2, take(decoded(body(7, 123, 456, 15, 2, 1, 1, 10), 5, 7, PRICE, 1, "room")).quantityDelta());
        assertEquals(2, take(gift(6, 16, 2, 1)).quantityDelta());
        assertEquals(1, take(gift(7, 15, 3, 1)).quantityDelta());
    }

    @Test void standaloneGiftsUseCountAndDeduplicateByStableBusinessKey() {
        var raw = gift(1, 0, 99, 3);
        var single = take(raw);
        assertNull(single.combo());
        assertFalse(single.backfill());
        assertEquals(3, single.quantityDelta());
        assertEquals(new BigDecimal("0.30"), single.valuation().valueYuan());
        assertEquals(new BigDecimal("0.30"), single.valueDeltaYuan());
        assertEquals(DUPLICATE, take(raw).valuation().reason());
        // Byte-identical standalone observations with distinct message IDs must both count.
        assertEquals(3, take(gift(2, 0, 99, 3)).quantityDelta());
        assertEquals(RECEIPT_CONFLICT, take(gift(1, 0, 99, 1)).valuation().reason());
        assertEquals(UNSTABLE_ID, take(gift(0, 0, 1, 1)).valuation().reason());
    }

    @Test void conflictingEvidenceDoesNotConsumeCapacityOrAdvanceTheCombo() {
        take(gift(1, 22, 1, 1));
        var oldKeyNewPayload = take(gift(1, 22, 8, 1));
        assertEquals(RECEIPT_CONFLICT, oldKeyNewPayload.valuation().reason());
        assertNull(oldKeyNewPayload.valuation().valueYuan());
        var otherPayload = decoded(body(4, 123, 456, 22, 1, 1, 1, 0), 2, 4, PRICE, 1, "room");
        assertEquals(RECEIPT_CONFLICT, take(otherPayload).valuation().reason());
        var sizeChange = take(gift(3, 22, 6, 2));
        assertEquals(GROUP_SIZE_CHANGED, sizeChange.valuation().reason());
        assertEquals(0, sizeChange.quantityDelta());
        assertNull(sizeChange.combo());
        assertEquals(1, tracker.size());
        assertEquals(0, tracker.discardBefore(Instant.ofEpochSecond(3)));
        assertEquals(GROUP_SIZE_CHANGED, take(gift(4, 22, 7, 1)).valuation().reason());
        assertEquals(1, take(gift(5, 23, 1, 1)).quantityDelta());
    }

    @Test void missingFieldsRequireReviewOnlyWhenThereIsACombo() {
        byte[] plain = concat(integer(0, 4), integer(2, 3), integer(3, 123), integer(4, 456), integer(41, 30));
        assertEquals(3, take(decoded(plain, 1, 4, PRICE, 1, "room")).quantityDelta());
        var partial = concat(plain, integer(39, 99));
        for (var data : List.of(partial, concat(partial, integer(8, 3)), concat(partial, integer(9, 4)))) {
            assertEquals(INVALID_COMBO, take(decoded(data, 2, 4, PRICE, 1, "room")).valuation().reason());
        }
        assertEquals(1, tracker.size());
        assertEquals(3, take(gift(2, 99, 1, 3)).quantityDelta());
    }

    @Test void catalogRetryAndWatermarkDoNotLoseOrReviveAGroup() {
        var wire = body(4, 123, 456, 7, 1, 1, 1, 10);
        var unpriced = BusinessTest.only(HuyaEvent.Gift.class, 6501, 1, wire);
        assertEquals(CATALOG_PENDING, take(unpriced).valuation().reason());
        assertEquals(0, tracker.size());
        var first = decoded(wire, 1, 4, PRICE, 1, "room");
        assertEquals(1, take(first).quantityDelta());
        assertEquals(3, take(gift(5, 7, 4, 1)).quantityDelta());
        assertTrue(take(gift(2, 7, 2, 1)).backfill());
        assertEquals(0, tracker.discardBefore(Instant.ofEpochSecond(4)));
        assertEquals(BEFORE_WATERMARK, take(first).valuation().reason());
        assertEquals(1, take(gift(6, 7, 5, 1)).quantityDelta());
    }

    @Test void allArrivalOrdersConvergeWithDuplicatesAndOnePermanentHole() {
        for (int[] order : new int[][]{
                {1, 2, 4}, {1, 4, 2}, {2, 1, 4}, {2, 4, 1}, {4, 1, 2}, {4, 2, 1}}) {
            var feed = new HuyaGiftComboTracker(3);
            long units = 0;
            BigDecimal amount = BigDecimal.ZERO;
            HuyaGiftComboTracker.Snapshot snapshot = null;
            for (int group : order) {
                var receipt = gift(group, 88, group, 10);
                var next = feed.accept(receipt, TARGET);
                units += next.quantityDelta();
                amount = amount.add(next.valuation().valueYuan());
                snapshot = next.combo();
                var duplicate = feed.accept(receipt, TARGET);
                assertEquals(0, duplicate.quantityDelta());
                assertNull(duplicate.valuation().valueYuan());
            }
            assertEquals(40, units);
            assertEquals(new BigDecimal("3.00"), amount);
            assertNotNull(snapshot);
            assertEquals(30, snapshot.observedQuantity());
            assertEquals(10, snapshot.internalMissingQuantity());
            assertEquals(new BigDecimal("1.00"), snapshot.estimatedGapValueYuan());
        }
    }

    @Test void rejectsInvalidFieldsAndPendingPricesBeforeMovingTheMaximum() {
        assertThrows(IllegalArgumentException.class, () -> new HuyaGiftComboTracker(0));
        assertEquals(UNSTABLE_ID, take(gift(0, 66, 1, 1)).valuation().reason());
        assertEquals(INVALID_COMBO, take(gift(1, 66, 0, 1)).valuation().reason());
        assertEquals(INVALID_COMBO, take(gift(1, 66, -1, 1)).valuation().reason());
        assertEquals(INVALID_COMBO, take(decoded(body(4, 123, 456, 66, 1, 9, 3, 30), 1, 4, PRICE, 1, "room"))
                .valuation().reason());
        assertEquals(MISSING_IDENTITY, take(decoded(body(4, 123, 0, 66, 1, 1, 1, 0), 1, 4, PRICE, 1, "room"))
                .valuation().reason());
        assertEquals(PRICE_MISMATCH, take(decoded(body(4, 123, 456, 66, 8, 1, 1, 20), 1, 4, PRICE, 1, "room"))
                .valuation().reason());
        assertEquals(QUANTITY_OVERFLOW, take(gift(1, 66, Long.MAX_VALUE, 2)).valuation().reason());
        assertEquals(0, tracker.size());
        assertEquals(1, take(gift(1, 66, 1, 1)).quantityDelta());
    }

    @Test void hugeJumpUsesSparseStateAndExactCatalogArithmetic() {
        for (long g : new long[]{1L, Long.MAX_VALUE}) {
            var event = decoded(body(4, 123, 456, 1, g, 1, 1, Long.MAX_VALUE), g == 1L ? 1 : 2,
                    4, Long.MAX_VALUE, 1, "room");
            var result = take(event);
            assertEquals(g == 1L ? 1 : Long.MAX_VALUE - 1, result.quantityDelta());
            if (g > 1) {
                assertEquals(2, result.combo().observedGroups());
                assertEquals(BigDecimal.valueOf(Long.MAX_VALUE, 2).multiply(BigDecimal.valueOf(g - 2)),
                        result.combo().estimatedGapValueYuan());
                assertEquals(BigDecimal.valueOf(Long.MAX_VALUE, 2).multiply(BigDecimal.valueOf(g)),
                        result.combo().totalValueYuan());
            }
        }
    }

    @Test void mixedGroupOrderAndRepeatedReceiptsCannotChangeTheFinalBalance() {
        // Sparse groups from M77: free through 34, paid through 39.
        var receipts = List.of(free(1, 77, 1, 1), free(2, 77, 34, 1),
                gift(3, 77, 36, 1), gift(4, 77, 39, 1));
        assertEquals(24, verifyMixedOrders(new ArrayList<>(receipts), 0));
    }

    private static int verifyMixedOrders(List<HuyaEvent.Gift> receipts, int index) {
        if (index < receipts.size()) {
            int tested = 0;
            for (int i = index; i < receipts.size(); i++) {
                Collections.swap(receipts, index, i);
                tested += verifyMixedOrders(receipts, index + 1);
                Collections.swap(receipts, index, i);
            }
            return tested;
        }
        var feed = new HuyaGiftComboTracker(receipts.size());
        BigDecimal sum = BigDecimal.ZERO;
        long quantity = 0;
        for (var event : receipts) {
            var row = feed.accept(event, TARGET);
            sum = sum.add(row.valueDeltaYuan());
            quantity += row.quantityDelta();
            assertEquals(sum, row.combo().totalValueYuan());
            assertEquals(quantity, row.combo().totalQuantity());
            var duplicate = feed.accept(event, TARGET);
            assertEquals(0, duplicate.valueDeltaYuan().signum());
            assertEquals(0, duplicate.quantityDelta());
        }
        assertEquals(39, quantity);
        assertEquals(new BigDecimal("0.50"), sum);
        return 1;
    }

    @Test void capacityRequiresExplicitCleanupAndKeepsAnActiveComboIntact() {
        var small = new HuyaGiftComboTracker(3);
        var first = gift(1, 7, 1, 1);
        var last = gift(4, 7, 4, 1);
        small.accept(first, TARGET);
        small.accept(gift(2, 0, 1, 2), TARGET);
        small.accept(gift(3, 7, 3, 1), TARGET);
        assertEquals(TRACKER_FULL, small.accept(last, TARGET).valuation().reason());
        assertEquals(DUPLICATE, small.accept(first, TARGET).valuation().reason());
        assertEquals(1, small.discardBefore(Instant.ofEpochSecond(3)));
        assertEquals(2, small.size());
        assertEquals(1, small.accept(last, TARGET).quantityDelta());
        assertEquals(3, small.discardBefore(Instant.ofEpochSecond(5)));
        assertEquals(0, small.size());
        assertEquals(BEFORE_WATERMARK, small.accept(last, TARGET).valuation().reason());
        assertThrows(IllegalArgumentException.class, () -> small.discardBefore(Instant.EPOCH));
    }

    @Test void concurrentDuplicateDeliveriesAreSerialized() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            var event = gift(1, 5, 3, 2);
            var results = new ArrayList<java.util.concurrent.Future<HuyaGiftComboTracker.Result>>();
            for (int i = 0; i < 32; i++) results.add(pool.submit(() -> take(event)));
            long delta = 0, eligible = 0;
            for (var future : results) {
                var result = future.get();
                delta += result.quantityDelta();
                if (result.valuation().status() == ELIGIBLE) eligible++;
            }
            assertEquals(6, delta);
            assertEquals(1, eligible);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void offlineReplayPreservesOriginalFieldsAndVectorSlots(@TempDir Path dir) throws Exception {
        var first = body(4, 123, 456, 23, 1, 2, 2, 0);
        var third = body(4, 123, 456, 23, 3, 2, 2, 0);
        var second = body(4, 123, 456, 23, 2, 2, 2, 0);
        try (var rec = new Recording(dir)) {
            rec.recordRaw(frame(batch(item(6501, 1, first), item(6501, 3, third)), "room", 1));
            rec.recordRaw(frame(batch(item(6501, 2, second), item(6501, 1, first)), "room", 2));
        }
        List<Long> deltas = new ArrayList<>();
        List<Integer> slots = new ArrayList<>();
        assertEquals(2, Replay.read(dir, new HuyaListener() {
            @Override public void onGift(HuyaEvent.Gift gift) {
                assertEquals(2, gift.count());
                assertEquals(0, gift.payTotalRaw());
                slots.add(gift.itemIndex());
                deltas.add(take(gift).quantityDelta());
            }
        }));
        assertEquals(List.of(2L, 4L, 0L, 0L), deltas);
        assertEquals(List.of(0, 1, 0, 1), slots);
    }
}
