package dev.huya.connect.sdk;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Optional standard-value policy. The evaluate methods are stateless and price one receipt.
 * For incremental quantities and duplicate suppression use {@link HuyaGiftComboTracker}.
 * For externally matched membership terms use {@link #evaluateMembership}.
 * @param status eligibility outcome
 * @param valueYuan standard value only for ELIGIBLE, otherwise null
 * @param reason explanation suitable for classification and review
 */
public record HuyaValuation(Status status, BigDecimal valueYuan, Reason reason) {
    /** Only ELIGIBLE supplies a value. PENDING needs review. UNPRICED covers observation-only products. */
    public enum Status {
        /** Standard value available before business deduplication. */ ELIGIBLE,
        /** Explicitly excluded. */ EXCLUDED,
        /** Observation only. */ UNPRICED,
        /** Review required. */ PENDING
    }
    /** Rule that determined the outcome. Do not promote a pending price mismatch to a paid event. */
    public enum Reason {
        /** Use the matched broadcast amount once. */ GIFT_AMOUNT,
        /** Guardian product rate applied to added days. */ GUARDIAN_STANDARD,
        /** Unrelated recipient. */ OTHER_PRESENTER,
        /** No stable message identifier. */ UNSTABLE_ID,
        /** Missing participant or target identity. */ MISSING_IDENTITY,
        /** Missing or negative amount. */ INVALID_AMOUNT,
        /** Unknown product classification or terms. */ UNKNOWN_PRODUCT,
        /** Directory match unavailable. */ CATALOG_PENDING,
        /** Quantity invalid or price comparison failed. */ PRICE_MISMATCH,
        /** Explicit zero amount. */ ZERO_AMOUNT,
        /** Catalog type 3 or an explicitly excluded gameplay input ID. */ GAMEPLAY_INPUT,
        /** Guardian entry only. */ GUARDIAN_ENTRY,
        /** Unpriced super fan evidence. */ SUPER_FAN,
        /** Unsupported event or outgoing frame. */ NOT_APPLICABLE,
        /** AI extension price and broadcast quantity agree with the amount. */ AI_GIFT_AMOUNT,
        /** Incomplete, malformed or conflicting AI extensions. */ INVALID_AI_EVIDENCE,
        /** Standard value of one primary super fan notice. */ SUPER_FAN_STANDARD,
        /** Receipt or group already observed by a combo tracker. */ DUPLICATE,
        /** A known message ID or group has different payload evidence. */ RECEIPT_CONFLICT,
        /** A combo lacks usable group fields or consistent item counts. */ INVALID_COMBO,
        /** A single combo reports more than one group size. */ GROUP_SIZE_CHANGED,
        /** The cumulative item count cannot be represented by a long. */ QUANTITY_OVERFLOW,
        /** Tracker capacity reached; retain this observation for retry. */ TRACKER_FULL,
        /** Older than the tracker's explicit retention boundary. */ BEFORE_WATERMARK,
        /** No receipt-specific terms or an unconfirmed award batch. */ MEMBERSHIP_UNCONFIRMED,
        /** Terms conflict with the notice, product or award records. */ INVALID_MEMBERSHIP_EVIDENCE,
        /** Only the verified paid portion of a membership term. */ SUPER_FAN_PAID_MONTHS,
        /** Promotional entitlement with no additional billable months. */ SUPER_FAN_BONUS,
        /** Standard Plus value of the matched prize months. */ PLUS_AWARD_MONTHS,
        /** Verified introductory rate on a 30-day initial opening. */ GUARDIAN_INTRODUCTORY,
        /** Verified automatic renewal rate on a 30-day renewal. */ GUARDIAN_AUTO_RENEWAL
    }
    private static final int GIFT_AMOUNT_SCALE = 2;
    private static final Set<String> KNOWN_INPUTS = Set.of("20261", "33373", "21499", "34197", "34253");
    static BigDecimal guardianValue(HuyaEvent.Guardian guardian) {
        var op = guardian.operation();
        if (op != HuyaEvent.Guardian.Operation.OPEN && op != HuyaEvent.Guardian.Operation.RENEW) return null;
        Long type = guardian.guardTypeRaw(), days = guardian.openDays();
        if (type == null || days == null || days <= 0) return null;
        int price = type == 0 ? 300 : type == 2 ? 1314 : type == 3 ? 9999 : 0;
        return price == 0 ? null : BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(30));
    }
    static HuyaValuation none(Status status, Reason reason) { return new HuyaValuation(status, null, reason); }
    /**
     * Evaluates an observation with the built-in exclusions for catalog type 3 and known input IDs.
     * @param event typed observation
     * @param target verified recipient UID
     * @return the suggested classification before business deduplication
     */
    public static HuyaValuation evaluate(HuyaEvent.Business event, String target) {
        return evaluate(event, target, Set.of());
    }
    /**
     * Catalog type 3 and configured inputs are excluded first. An explicit zero is excluded
     * even without a price or stable ID. A missing or negative amount needs review.
     * For eligible gifts the value is the reported total divided by 100 exactly once.
     * Payment codes are diagnostic only. Evaluate separate rewards on their own evidence.
     * Guardian value uses the product standard times positive open days divided by 30.
     * A primary ordinary or Plus notice counts for 6 or 30 yuan.
     * Supplemental notices are unpriced. AI gift prices come from the same broadcast.
     * @param event typed observation
     * @param target verified recipient UID
     * @param inputGiftIds additional gameplay input IDs valid at observation time
     * @return classification and optional standard value, never an instruction to post a balance
     */
    public static HuyaValuation evaluate(HuyaEvent.Business event, String target, Set<String> inputGiftIds) {
        if (!"in".equals(event.raw().direction()) || !(event instanceof HuyaEvent.Gift
                || event instanceof HuyaEvent.Guardian || event instanceof HuyaEvent.SuperFan))
            return none(Status.EXCLUDED, Reason.NOT_APPLICABLE);
        if (event instanceof HuyaEvent.SuperFan fan && !fan.primaryNotice())
            return none(Status.UNPRICED, Reason.SUPER_FAN);
        if (event.presenterUid() == null || event.presenterUid().isBlank() || "0".equals(event.presenterUid())
                || target == null || target.isBlank())
            return none(Status.PENDING, Reason.MISSING_IDENTITY);
        if (!target.equals(event.presenterUid())) return none(Status.EXCLUDED, Reason.OTHER_PRESENTER);
        if (event instanceof HuyaEvent.SuperFan fan) return superFan(fan);
        if (event instanceof HuyaEvent.Guardian guard) {
            if (guard.operation() == HuyaEvent.Guardian.Operation.ENTRY) return none(Status.EXCLUDED, Reason.GUARDIAN_ENTRY);
            if (guard.businessKey() == null) return none(Status.PENDING, Reason.UNSTABLE_ID);
            if (guard.guardianUid() == null || "0".equals(guard.guardianUid())) return none(Status.PENDING, Reason.MISSING_IDENTITY);
            BigDecimal value = guardianValue(guard);
            return value == null ? none(Status.PENDING, Reason.UNKNOWN_PRODUCT)
                    : new HuyaValuation(Status.ELIGIBLE, value, Reason.GUARDIAN_STANDARD);
        }
        return gift((HuyaEvent.Gift) event, inputGiftIds);
    }
    /**
     * Revalues one membership notice using terms independently linked to that receipt.
     * Missing terms leave a priceable notice pending. Supplemental evidence, unstable IDs,
     * unsupported products, entries and other presenters retain their original classification.
     * Replace the prior estimate by business key. Never add both values.
     * @param event a guardian or super fan observation
     * @param target verified recipient UID
     * @param evidence terms for this receipt, or null if unresolved
     * @return complete replacement amount or a non-monetary decision
     */
    public static HuyaValuation evaluateMembership(HuyaEvent.Business event, String target,
                                                   HuyaMembershipEvidence evidence) {
        if (!(event instanceof HuyaEvent.SuperFan || event instanceof HuyaEvent.Guardian))
            return none(Status.EXCLUDED, Reason.NOT_APPLICABLE);
        var standard = evaluate(event, target);
        if (standard.status() != Status.ELIGIBLE) return standard;
        if (evidence == null) return none(Status.PENDING, Reason.MEMBERSHIP_UNCONFIRMED);
        return evidence.apply(event, standard);
    }
    private static HuyaValuation superFan(HuyaEvent.SuperFan fan) {
        if (fan.businessKey() == null) return none(Status.PENDING, Reason.UNSTABLE_ID);
        // Primary notices often omit the viewer UID. This is a per-presenter value only.
        if (fan.product() == null) return none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
        return switch (fan.product()) {
            case ORDINARY -> new HuyaValuation(Status.ELIGIBLE, BigDecimal.valueOf(600, 2), Reason.SUPER_FAN_STANDARD);
            case PLUS -> new HuyaValuation(Status.ELIGIBLE, BigDecimal.valueOf(3000, 2), Reason.SUPER_FAN_STANDARD);
            case UNKNOWN -> none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
        };
    }
    private static boolean isInputId(Long giftId, Set<String> inputGiftIds) {
        if (giftId == null || giftId <= 0) return false;
        String id = giftId.toString();
        return KNOWN_INPUTS.contains(id) || inputGiftIds.contains(id);
    }
    private static HuyaValuation gift(HuyaEvent.Gift gift, Set<String> inputGiftIds) {
        var catalog = gift.catalog();
        Integer type = catalog.propsTypeRaw();
        if (Integer.valueOf(3).equals(type) || isInputId(gift.giftId(), inputGiftIds))
            return none(Status.EXCLUDED, Reason.GAMEPLAY_INPUT);
        Long total = gift.payTotalRaw();
        if (Long.valueOf(0).equals(total)) return none(Status.EXCLUDED, Reason.ZERO_AMOUNT);
        if (gift.giftId() == null || gift.giftId() <= 0) return none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
        if (gift.businessKey() == null) return none(Status.PENDING, Reason.UNSTABLE_ID);
        if (gift.senderUid() == null || gift.senderUid().isBlank() || "0".equals(gift.senderUid()))
            return none(Status.PENDING, Reason.MISSING_IDENTITY);
        if (total == null || total < 0) return none(Status.PENDING, Reason.INVALID_AMOUNT);
        var evidence = HuyaAiGift.inspect(gift.giftId(), gift.businessData());
        if (evidence.invalid()) return none(Status.PENDING, Reason.INVALID_AI_EVIDENCE);
        var ai = evidence.product();
        // Prices validate the reported total. They never supply a replacement amount.
        long unitPrice;
        if (catalog.status() == HuyaCatalogMatch.Status.MATCHED) {
            if (!Integer.valueOf(1).equals(type) && !Integer.valueOf(2).equals(type))
                return none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
            if (catalog.priceRaw() == null || (ai != null && ai.priceRaw() != catalog.priceRaw()))
                return none(Status.PENDING, Reason.PRICE_MISMATCH);
            unitPrice = catalog.priceRaw();
        } else if (ai != null && (catalog.status() == HuyaCatalogMatch.Status.GIFT_NOT_FOUND
                || catalog.status() == HuyaCatalogMatch.Status.CATALOG_UNAVAILABLE)) {
            unitPrice = ai.priceRaw();
        } else {
            return none(Status.PENDING, Reason.CATALOG_PENDING);
        }
        if (gift.count() == null || gift.count() <= 0 || !gift.matchesUnitPrice(unitPrice))
            return none(Status.PENDING, Reason.PRICE_MISMATCH);
        return new HuyaValuation(Status.ELIGIBLE, BigDecimal.valueOf(total, GIFT_AMOUNT_SCALE),
                ai == null ? Reason.GIFT_AMOUNT : Reason.AI_GIFT_AMOUNT);
    }
}
