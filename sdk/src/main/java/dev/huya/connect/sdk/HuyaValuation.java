package dev.huya.connect.sdk;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Optional stateless standard-value policy. No balances, settlement or deduplication are performed.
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
        /** Excluded gameplay input. */ GAMEPLAY_INPUT,
        /** Guardian entry only. */ GUARDIAN_ENTRY,
        /** Unpriced super fan evidence. */ SUPER_FAN,
        /** Unsupported event or outgoing frame. */ NOT_APPLICABLE
    }
    private static final Set<String> KNOWN_INPUTS = Set.of("20261", "33373");
    static BigDecimal guardianValue(HuyaEvent.Guardian guardian) {
        var op = guardian.operation();
        if (op != HuyaEvent.Guardian.Operation.OPEN && op != HuyaEvent.Guardian.Operation.RENEW) return null;
        Long type = guardian.guardTypeRaw(), days = guardian.openDays();
        if (type == null || days == null || days <= 0) return null;
        int price = type == 0 ? 300 : type == 2 ? 1314 : type == 3 ? 9999 : 0;
        return price == 0 ? null : BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(30));
    }
    private static HuyaValuation none(Status status, Reason reason) { return new HuyaValuation(status, null, reason); }
    /**
     * Evaluates an observation with only the built-in gameplay exclusions.
     * @param event typed observation
     * @param target verified recipient UID
     * @return the suggested classification before business deduplication
     */
    public static HuyaValuation evaluate(HuyaEvent.Business event, String target) {
        return evaluate(event, target, Set.of());
    }
    /**
     * Excludes additional confirmed input products. Guardian value uses the product standard times
     * positive open days divided by 30. Super fan evidence is always unpriced.
     * @param event typed observation
     * @param target verified recipient UID
     * @param inputGiftIds additional gameplay input IDs valid at observation time
     * @return classification and optional standard value, never an instruction to post a balance
     */
    public static HuyaValuation evaluate(HuyaEvent.Business event, String target, Set<String> inputGiftIds) {
        if (event instanceof HuyaEvent.SuperFan) return none(Status.UNPRICED, Reason.SUPER_FAN);
        if (!"in".equals(event.raw().direction()) || !(event instanceof HuyaEvent.Gift || event instanceof HuyaEvent.Guardian))
            return none(Status.EXCLUDED, Reason.NOT_APPLICABLE);
        if (event.presenterUid() == null || "0".equals(event.presenterUid()) || target == null || target.isBlank())
            return none(Status.PENDING, Reason.MISSING_IDENTITY);
        if (!target.equals(event.presenterUid())) return none(Status.EXCLUDED, Reason.OTHER_PRESENTER);
        if (event instanceof HuyaEvent.Guardian guard) {
            if (guard.operation() == HuyaEvent.Guardian.Operation.ENTRY) return none(Status.EXCLUDED, Reason.GUARDIAN_ENTRY);
            if (guard.businessKey() == null) return none(Status.PENDING, Reason.UNSTABLE_ID);
            if (guard.guardianUid() == null || "0".equals(guard.guardianUid())) return none(Status.PENDING, Reason.MISSING_IDENTITY);
            BigDecimal value = guardianValue(guard);
            return value == null ? none(Status.PENDING, Reason.UNKNOWN_PRODUCT)
                    : new HuyaValuation(Status.ELIGIBLE, value, Reason.GUARDIAN_STANDARD);
        }
        var gift = (HuyaEvent.Gift) event;
        if (gift.giftId() == null || gift.giftId() <= 0) return none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
        String id = gift.giftId().toString();
        if (KNOWN_INPUTS.contains(id) || inputGiftIds.contains(id)) return none(Status.EXCLUDED, Reason.GAMEPLAY_INPUT);
        if (gift.businessKey() == null) return none(Status.PENDING, Reason.UNSTABLE_ID);
        if (gift.senderUid() == null || "0".equals(gift.senderUid())) return none(Status.PENDING, Reason.MISSING_IDENTITY);
        if (gift.payTotalRaw() == null || gift.payTotalRaw() < 0) return none(Status.PENDING, Reason.INVALID_AMOUNT);
        if (gift.payTotalRaw() == 0) return none(Status.EXCLUDED, Reason.ZERO_AMOUNT);
        if (gift.catalog().status() != HuyaCatalogMatch.Status.MATCHED) return none(Status.PENDING, Reason.CATALOG_PENDING);
        Integer type = gift.catalog().propsTypeRaw();
        if (type != 1 && type != 2) return none(Status.PENDING, Reason.UNKNOWN_PRODUCT);
        if (gift.count() == null || gift.count() <= 0 || !Boolean.TRUE.equals(gift.matchesCatalogPrice()))
            return none(Status.PENDING, Reason.PRICE_MISMATCH);
        return new HuyaValuation(Status.ELIGIBLE, BigDecimal.valueOf(gift.payTotalRaw(), 2), Reason.GIFT_AMOUNT);
    }
}
