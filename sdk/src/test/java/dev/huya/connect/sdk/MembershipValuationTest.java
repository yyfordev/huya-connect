package dev.huya.connect.sdk;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static dev.huya.connect.sdk.BusinessTest.guard;
import static dev.huya.connect.sdk.BusinessTest.only;
import static dev.huya.connect.sdk.HuyaMembershipEvidence.*;
import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;
import static dev.huya.connect.sdk.Jce.*;
import static org.junit.jupiter.api.Assertions.*;

class MembershipValuationTest {
    private static HuyaEvent.SuperFan fan(long id, String label, long viewer) {
        var block = RoomQueryTest.vector(2, string(2, "avatar"), string(0, "viewer"),
                string(0, "为主播开通了"), string(0, label));
        return only(HuyaEvent.SuperFan.class, 2001231, id, concat(integer(0, 123),
                RoomQueryTest.vector(2, block, block), integer(6, viewer)));
    }

    private static HuyaValuation price(HuyaEvent.Business notice, Terms terms) {
        return HuyaValuation.evaluateMembership(notice, "123", forNotice(notice, terms));
    }

    private static PlusAward award(String key, int id, int quantity, int copies) {
        return new PlusAward(key, "123", "456", id, quantity, copies);
    }

    private static void pending(HuyaValuation value, HuyaValuation.Reason reason) {
        assertEquals(new HuyaValuation(PENDING, null, reason), value);
    }

    @Test void standardEstimatesRemainAvailableButCannotConfirmATerm() {
        for (var notice : List.of(fan(1, "超粉", 0), fan(2, "超粉Plus", 0), guard(0, 0, 2, 30))) {
            assertEquals(ELIGIBLE, HuyaValuation.evaluate(notice, "123").status());
            pending(HuyaValuation.evaluateMembership(notice, "123", null), MEMBERSHIP_UNCONFIRMED);
            pending(price(notice, null), MEMBERSHIP_UNCONFIRMED);
        }
    }

    @Test void attributedPaidMonthsReplaceOneNoticeAndExcludeBonusMonths() {
        var ordinary = fan(1, "超粉", 0);
        var plus = fan(2, "超粉Plus", 0);
        assertEquals(new HuyaValuation(EXCLUDED, null, SUPER_FAN_BONUS), price(ordinary, new FanTerm(0, 1)));
        assertEquals(new HuyaValuation(EXCLUDED, null, SUPER_FAN_BONUS), price(plus, new FanTerm(0, 3)));
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("12.00"), SUPER_FAN_PAID_MONTHS),
                price(ordinary, new FanTerm(2, 1)));
        assertEquals(new BigDecimal("90.00"), price(plus, new FanTerm(3, 2)).valueYuan());
        for (var bad : List.of(new FanTerm(0, 0), new FanTerm(-1, 0), new FanTerm(1, -1),
                new FanTerm(Long.MAX_VALUE, 1))) {
            pending(price(ordinary, bad), INVALID_MEMBERSHIP_EVIDENCE);
        }
    }

    @Test void supplementalAndUnstableReceiptsNeverBecomeOrders() {
        var hint = only(HuyaEvent.SuperFan.class, 10079, 1,
                concat(head(0, 10), string(0, "续费超粉"), head(0, 11), integer(2, 123)));
        var state = only(HuyaEvent.SuperFan.class, 6245, 2, concat(integer(0, 456), integer(1, 123),
                head(2, 10), integer(0, 999), integer(3, 1), head(0, 11), integer(3, 2)));
        for (var event : List.of(hint, state)) {
            assertEquals(new HuyaValuation(UNPRICED, null, SUPER_FAN), price(event, new FanTerm(1, 0)));
        }
        pending(price(fan(0, "超粉", 0), new FanTerm(1, 0)), UNSTABLE_ID);
        pending(price(fan(1, "超粉和续费超粉Plus", 0), new FanTerm(1, 0)), UNKNOWN_PRODUCT);
        var gift = only(HuyaEvent.Gift.class, 6501, 10, BusinessTest.gift(4, 100));
        assertEquals(NOT_APPLICABLE, price(gift, new FanTerm(1, 0)).reason());
    }

    @Test void evidenceIsBoundToTheOriginalRoomKeyAndPayload() {
        var original = fan(1, "超粉", 0);
        var binding = forNotice(original, new FanTerm(1, 0));
        assertEquals(OTHER_PRESENTER, HuyaValuation.evaluateMembership(original, "999", binding).reason());
        for (var other : List.of(fan(2, "超粉", 0), fan(1, "超粉Plus", 0), fan(1, "超粉", 456))) {
            pending(HuyaValuation.evaluateMembership(other, "123", binding), RECEIPT_CONFLICT);
        }
        var otherRoom = new HuyaMembershipEvidence("999", binding.key(), binding.payloadSha256(), binding.terms());
        pending(HuyaValuation.evaluateMembership(original, "123", otherRoom), RECEIPT_CONFLICT);
        assertEquals(new BigDecimal("6.00"),
                HuyaValuation.evaluateMembership(fan(1, "超粉", 0), "123", binding).valueYuan());
    }

    @Test void newAndAutomaticTariffsRequireTheCorrectProductOperationAndThirtyDays() {
        var open = guard(0, 0, 1, 30);
        var renew = guard(0, 0, 2, 30);
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("188.00"), GUARDIAN_INTRODUCTORY),
                price(open, GuardianRate.INTRODUCTORY));
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("268.00"), GUARDIAN_AUTO_RENEWAL),
                price(renew, GuardianRate.AUTO_RENEWAL));
        pending(price(open, GuardianRate.AUTO_RENEWAL), INVALID_MEMBERSHIP_EVIDENCE);
        pending(price(renew, GuardianRate.INTRODUCTORY), INVALID_MEMBERSHIP_EVIDENCE);
        for (var other : List.of(guard(0, 0, 1, 60), guard(2, 0, 1, 30), guard(3, 0, 2, 30))) {
            assertEquals(HuyaValuation.evaluate(other, "123"), price(other, GuardianRate.STANDARD));
            pending(price(other, GuardianRate.INTRODUCTORY), INVALID_MEMBERSHIP_EVIDENCE);
            pending(price(other, GuardianRate.AUTO_RENEWAL), INVALID_MEMBERSHIP_EVIDENCE);
        }
        assertEquals(GUARDIAN_ENTRY, price(guard(0, 1, 1, 30), GuardianRate.INTRODUCTORY).reason());
        pending(price(guard(0, 0, 7, 30), GuardianRate.STANDARD), UNKNOWN_PRODUCT);
        pending(price(renew, new FanTerm(1, 0)), INVALID_MEMBERSHIP_EVIDENCE);
        pending(price(fan(2, "超粉", 0), GuardianRate.STANDARD), INVALID_MEMBERSHIP_EVIDENCE);
    }

    @Test void repeatedScreensAreOnePrizeAndSingleTiersReplaceTheEstimate() {
        var plus = fan(1, "超粉Plus", 456);
        for (int months : List.of(1, 3, 6, 12)) {
            var row = award("one", 17900 + months, 1, 1);
            var terms = new PlusAwards(List.of(row, row, row), null);
            assertEquals(new HuyaValuation(ELIGIBLE, BigDecimal.valueOf(3000L * months, 2), PLUS_AWARD_MONTHS),
                    price(plus, terms));
        }
    }

    @Test void distinctRowQuantitiesRemainSeparateAndRequireACorroboratedBatch() {
        var plus = fan(1, "超粉Plus", 0);
        var single = award("same-second-qty1", 17901, 1, 1);
        var pair = award("same-second-qty2", 17901, 2, 1);
        var rows = List.of(pair, single, single, pair);
        pending(price(plus, new PlusAwards(rows, null)), MEMBERSHIP_UNCONFIRMED);
        assertEquals(new HuyaValuation(ELIGIBLE, new BigDecimal("90.00"), PLUS_AWARD_MONTHS),
                price(plus, new PlusAwards(rows, 3L)));
        var other = new PlusAward("other", "123", "789", 17901, 1, 1);
        pending(price(plus, new PlusAwards(List.of(single, other), 2L)), INVALID_MEMBERSHIP_EVIDENCE);
    }

    @Test void corroboratedBatchUsesRowQuantityAndMaximumSameScreenCopiesExactlyOnce() {
        // 15 single months, two 3-month and two 6-month awards across 16 distinct rows.
        var rows = new ArrayList<PlusAward>();
        for (int i = 0; i < 12; i++) rows.add(award("r" + i, 17901, 1, 1));
        rows.add(award("r0", 17901, 1, 2));
        rows.add(award("r0", 17901, 1, 1));
        rows.add(award("r1", 17901, 1, 2));
        rows.add(award("r12", 17901, 1, 1));
        rows.add(award("r13", 17903, 2, 1));
        rows.add(award("r14", 17906, 1, 1));
        rows.add(award("r15", 17906, 1, 1));
        var plus = fan(1, "超粉Plus", 0);
        pending(price(plus, new PlusAwards(rows, null)), MEMBERSHIP_UNCONFIRMED);
        pending(price(plus, new PlusAwards(rows, 32L)), INVALID_MEMBERSHIP_EVIDENCE);
        var terms = new PlusAwards(rows, 33L);
        rows.clear();
        assertEquals(new BigDecimal("990.00"), price(plus, terms).valueYuan());
        assertEquals(new BigDecimal("30.00"), HuyaValuation.evaluate(plus, "123").valueYuan());
    }

    @Test void unconfirmedMultiplePrizesAndInconsistentRowsCannotInflateValue() {
        var plus = fan(1, "超粉Plus", 456);
        var one = award("one", 17901, 1, 1);
        for (var rows : List.of(List.<PlusAward>of(), List.of(one, award("three", 17903, 1, 1)),
                List.of(one, award("six", 17906, 1, 1)), List.of(award("one", 17901, 2, 1)),
                List.of(award("one", 17901, 1, 2)))) {
            pending(price(plus, new PlusAwards(rows, null)), MEMBERSHIP_UNCONFIRMED);
        }
        for (var bad : List.of(award("one", 17903, 1, 1), award("one", 17901, 2, 1),
                award("", 17901, 1, 1), award("two", 17902, 1, 1), award("two", 17901, 0, 1),
                award("two", 17901, 1, -1), new PlusAward("two", "999", "456", 17901, 1, 1),
                new PlusAward("two", "123", "987", 17901, 1, 1))) {
            pending(price(plus, new PlusAwards(List.of(one, bad), 2L)), INVALID_MEMBERSHIP_EVIDENCE);
        }
        pending(price(fan(2, "超粉", 0), new PlusAwards(List.of(one), null)), INVALID_MEMBERSHIP_EVIDENCE);
        var huge = award("many", 17912, Integer.MAX_VALUE, Integer.MAX_VALUE);
        pending(price(plus, new PlusAwards(List.of(huge), null)), QUANTITY_OVERFLOW);
    }
}
