package dev.huya.connect.sdk;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;

import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;
import static dev.huya.connect.sdk.HuyaValuation.none;

/**
 * Terms independently linked by the caller to a single primary notice.
 * The SDK does not infer a purchase from text, time, a leaderboard or an expiry date.
 * Keep the original evidence and enforce unique award allocation in the tenant's ledger.
 * @param roomId observation room
 * @param key original stable business identity
 * @param payloadSha256 original item digest
 * @param terms verified terms, or null while awaiting confirmation
 */
public record HuyaMembershipEvidence(String roomId, HuyaMessageKey key, String payloadSha256, Terms terms) {
    /** A single alternative to the per-notice estimate. */
    public sealed interface Terms permits FanTerm, GuardianRate, PlusAwards { }

    /**
     * Terms attributed to this notice alone. For a promotional grant use zero paid months.
     * @param paidMonths number of paid months, exclusive of bonuses
     * @param bonusMonths additional months with no independent charge
     */
    public record FanTerm(long paidMonths, long bonusMonths) implements Terms { }

    /** The caller must confirm the tariff independently of the operation code. */
    public enum GuardianRate implements Terms {
        /** Standard tariff for the product and days in the receipt. */ STANDARD,
        /** First 30-day subscription to the type 0 product. */ INTRODUCTORY,
        /** Automatic 30-day renewal of the type 0 product. */ AUTO_RENEWAL
    }

    /**
     * One matched row from the public Plus prize pool (179), after validating the pool configuration.
     * @param awardKey stable row identity across snapshots, excluding snapshot ID and multiplicity
     * @param presenterUid verified recipient of the award
     * @param userUid winner identified by the source
     * @param awardId 17901, 17903, 17906 or 17912
     * @param quantity number of prizes within one row
     * @param copies occurrences of this row in one snapshot
     */
    public record PlusAward(String awardKey, String presenterUid, String userUid, int awardId,
                            int quantity, int copies) {
        private int months() {
            return switch (awardId) {
                case 17901 -> 1;
                case 17903 -> 3;
                case 17906 -> 6;
                case 17912 -> 12;
                default -> 0;
            };
        }
    }

    /**
     * Only pass rows uniquely allocated to this one Plus notice. Multi-prize batches require
     * an independently corroborated total. Repeated snapshots keep the largest multiplicity.
     * @param rows matched rows, including any overlapping snapshots
     * @param confirmedMonths independently supported total for this batch, nullable for one prize
     */
    public record PlusAwards(List<PlusAward> rows, Long confirmedMonths) implements Terms {
        /**
         * Makes an immutable copy of the observations.
         * @param rows snapshots of the matched prize rows
         * @param confirmedMonths independently supported total, if available
         */
        public PlusAwards { rows = List.copyOf(rows); }
    }

    /**
     * Binds the supplied terms at the time of matching. Persist this binding for later replay.
     * @param notice original observation
     * @param terms externally established terms
     * @return receipt-specific evidence without retaining the original frame
     */
    public static HuyaMembershipEvidence forNotice(HuyaEvent.Business notice, Terms terms) {
        return new HuyaMembershipEvidence(notice.roomId(), notice.businessKey(), notice.message().payloadSha256(), terms);
    }

    HuyaValuation apply(HuyaEvent.Business notice, HuyaValuation standard) {
        if (roomId == null || roomId.isBlank() || !roomId.equals(notice.roomId())
                || key == null || !key.equals(notice.businessKey())
                || payloadSha256 == null || payloadSha256.isBlank()
                || !payloadSha256.equals(notice.message().payloadSha256())) {
            return none(PENDING, RECEIPT_CONFLICT);
        }
        if (terms == null) return none(PENDING, MEMBERSHIP_UNCONFIRMED);
        if (notice instanceof HuyaEvent.Guardian guard && terms instanceof GuardianRate rate) {
            return guardian(guard, rate, standard);
        }
        if (notice instanceof HuyaEvent.SuperFan fan) {
            if (terms instanceof FanTerm term) {
                if (term.paidMonths < 0 || term.bonusMonths < 0
                        || term.paidMonths > Long.MAX_VALUE - term.bonusMonths) return invalid();
                if (term.paidMonths == 0) return term.bonusMonths > 0 ? none(EXCLUDED, SUPER_FAN_BONUS) : invalid();
                return months(standard, term.paidMonths, SUPER_FAN_PAID_MONTHS);
            }
            if (terms instanceof PlusAwards awards && fan.product() == HuyaEvent.SuperFan.Product.PLUS) {
                return plus(fan, awards, standard);
            }
        }
        return invalid();
    }

    private static HuyaValuation guardian(HuyaEvent.Guardian guard, GuardianRate rate, HuyaValuation standard) {
        if (rate == GuardianRate.STANDARD) return standard;
        if (guard.guardTypeRaw() != 0 || guard.openDays() != 30) return invalid();
        if (rate == GuardianRate.INTRODUCTORY && guard.operation() == HuyaEvent.Guardian.Operation.OPEN)
            return new HuyaValuation(ELIGIBLE, BigDecimal.valueOf(18800, 2), GUARDIAN_INTRODUCTORY);
        if (rate == GuardianRate.AUTO_RENEWAL && guard.operation() == HuyaEvent.Guardian.Operation.RENEW)
            return new HuyaValuation(ELIGIBLE, BigDecimal.valueOf(26800, 2), GUARDIAN_AUTO_RENEWAL);
        return invalid();
    }

    private static HuyaValuation plus(HuyaEvent.SuperFan fan, PlusAwards awards, HuyaValuation standard) {
        if (awards.rows.isEmpty()) return none(PENDING, MEMBERSHIP_UNCONFIRMED);
        var distinct = new HashMap<String, PlusAward>();
        String winner = fan.userUid();
        for (var row : awards.rows) {
            if (row.awardKey == null || row.awardKey.isBlank() || row.quantity <= 0 || row.copies <= 0
                    || row.months() == 0 || !fan.presenterUid().equals(row.presenterUid)
                    || row.userUid == null || row.userUid.isBlank() || "0".equals(row.userUid)) return invalid();
            if (winner == null) winner = row.userUid;
            if (!winner.equals(row.userUid)) return invalid();
            var previous = distinct.get(row.awardKey);
            if (previous != null) {
                if (previous.awardId != row.awardId || previous.quantity != row.quantity) return invalid();
                if (previous.copies >= row.copies) continue;
            }
            distinct.put(row.awardKey, row);
        }
        long total = 0;
        boolean multiple = distinct.size() > 1;
        try {
            for (var row : distinct.values()) {
                long count = (long) row.quantity * row.copies;
                if (count > 1) multiple = true;
                total = Math.addExact(total, Math.multiplyExact(count, row.months()));
            }
        } catch (ArithmeticException overflow) {
            return none(PENDING, QUANTITY_OVERFLOW);
        }
        if (awards.confirmedMonths != null) {
            if (awards.confirmedMonths != total) return invalid();
        } else if (multiple) {
            return none(PENDING, MEMBERSHIP_UNCONFIRMED);
        }
        return months(standard, total, PLUS_AWARD_MONTHS);
    }

    private static HuyaValuation months(HuyaValuation standard, long months, HuyaValuation.Reason reason) {
        return new HuyaValuation(ELIGIBLE, standard.valueYuan().multiply(BigDecimal.valueOf(months)), reason);
    }

    private static HuyaValuation invalid() {
        return none(PENDING, INVALID_MEMBERSHIP_EVIDENCE);
    }
}
