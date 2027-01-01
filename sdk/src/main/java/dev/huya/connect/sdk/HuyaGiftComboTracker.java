package dev.huya.connect.sdk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

import static dev.huya.connect.sdk.HuyaValuation.Reason.*;
import static dev.huya.connect.sdk.HuyaValuation.Status.*;

/**
 * Optional, bounded, single-feed gift accounting. Feed one typed gift at a time, in delivery
 * order, to one tracker per tenant. The same API works in live callbacks and offline replay.
 * No raw frames or gift objects are retained. Calls on an instance are serialized.
 *
 * <p>Keep a durable receipt ledger separately. After restart, rebuild the active window from
 * committed receipts before processing new gifts. For the merged value, sum only
 * {@link Result#valueDeltaYuan()}. For a receipt-only ledger, use {@link Result#valuation()}.
 */
public final class HuyaGiftComboTracker {
    private static final BigDecimal ZERO = BigDecimal.valueOf(0, 2);

    /**
     * A combo can span reconnects. The observation room and actual recipient are separate.
     * @param roomId observation room
     * @param presenterUid actual recipient
     * @param senderUid sender
     * @param giftId gift product
     * @param comboSequenceId nonzero protocol combo identifier
     */
    public record Key(String roomId, String presenterUid, String senderUid, long giftId,
                      String comboSequenceId) { }

    /**
     * Current state after accepting a previously unseen group. Replace any previous snapshot
     * for this key. An unseen prefix may belong to an earlier observation period.
     * @param key combo identity
     * @param countByGroup observed fixed group size
     * @param minGroup smallest observed group number
     * @param maxGroup largest observed group number
     * @param observedGroups distinct group numbers actually received
     * @param observedValueYuan sum of eligible observed receipts
     * @param leadingGapValueYuan value inferred for the prefix from the first group in numeric order
     * @param internalGapValueYuan value inferred for internal gaps from their respective right endpoints
     * @param unpricedGapQuantity missing items lacking enough evidence to extrapolate a positive receipt
     */
    public record Snapshot(Key key, long countByGroup, long minGroup, long maxGroup,
                           int observedGroups, BigDecimal observedValueYuan, BigDecimal leadingGapValueYuan,
                           BigDecimal internalGapValueYuan, long unpricedGapQuantity) {
        /** @return inferred total through the highest group, including any unseen prefix */
        public long totalQuantity() { return Math.multiplyExact(maxGroup, countByGroup); }

        /** @return items backed by observed, distinct group numbers */
        public long observedQuantity() { return Math.multiplyExact(observedGroups, countByGroup); }

        /** @return inferred items preceding the lowest observed group */
        public long leadingMissingQuantity() { return Math.multiplyExact(minGroup - 1, countByGroup); }

        /** @return inferred items strictly between observed groups */
        public long internalMissingQuantity() {
            return Math.multiplyExact(maxGroup - minGroup + 1 - observedGroups, countByGroup);
        }

        /** @return inferred prefix and internal value combined, or null if no positive amount was inferred */
        public BigDecimal estimatedGapValueYuan() {
            BigDecimal sum = leadingGapValueYuan.add(internalGapValueYuan);
            return sum.signum() == 0 ? null : sum;
        }

        /** @return cumulative value under the merged-group rule, excluding unpriced items */
        public BigDecimal totalValueYuan() {
            return observedValueYuan.add(leadingGapValueYuan).add(internalGapValueYuan);
        }
    }

    /**
     * Incremental accounting for one observation. Each missing group inherits the payment
     * evidence of the next observed group in numeric order. A late fill can reduce the value
     * even when the receipt itself was free. Quantities never decrease.
     * @param quantityDelta new quantity through the highest group, or count for a standalone gift
     * @param valuation value of this newly observed receipt only; duplicates have no value
     * @param combo updated snapshot, null for standalone gifts or rejected observations
     * @param valueDeltaYuan signed change in merged value, including this receipt and any correction
     */
    public record Result(long quantityDelta, HuyaValuation valuation, Snapshot combo, BigDecimal valueDeltaYuan) {
        private Result(long quantityDelta, HuyaValuation valuation) {
            this(quantityDelta, valuation, null, observedValue(valuation));
        }

        /** @return true if this observation supplied a previously unseen group below the maximum */
        public boolean backfill() { return combo != null && quantityDelta == 0; }
    }

    private record Receipt(String digest, Instant at, Key key) { }

    private static BigDecimal observedValue(HuyaValuation valuation) {
        return valuation.status() == ELIGIBLE ? valuation.valueYuan() : ZERO;
    }

    // A null rate is unresolved. A zero rate is a known free or excluded group.
    private record Group(String digest, BigDecimal rate) {
        static Group from(HuyaEvent.Gift gift, HuyaValuation value) {
            BigDecimal rate = observedValue(value);
            if (value.status() == ELIGIBLE && (gift.catalog().status() != HuyaCatalogMatch.Status.MATCHED
                    || !gift.hasPayId() || "0".equals(gift.payId()))) {
                rate = null;
            }
            return new Group(gift.message().payloadSha256(), rate);
        }

        BigDecimal inferred(long groups) {
            return rate == null || groups == 0 ? ZERO : rate.multiply(BigDecimal.valueOf(groups));
        }
    }

    private static final class Combo {
        final long size;
        final NavigableMap<Long, Group> groups = new TreeMap<>();
        BigDecimal observed = ZERO;
        BigDecimal inferred = ZERO;
        long unpricedGroups;
        Instant latest;
        boolean sizeConflict;

        Combo(HuyaEvent.Gift gift) {
            size = gift.countByGroup();
            latest = gift.raw().receivedAt();
        }

        void touch(Instant at) {
            if (latest.isBefore(at)) latest = at;
        }

        Result add(Key key, HuyaEvent.Gift gift, HuyaValuation value, long quantityDelta) {
            long n = gift.group();
            Long left = groups.lowerKey(n);
            var right = groups.higherEntry(n);
            long span = n - (left == null ? 0 : left);
            Group current = Group.from(gift, value);

            // Before inserting n, the successor priced all of (left, n] as missing.
            // Reassign only that interval. The new receipt itself is no longer a gap.
            BigDecimal change = current.inferred(span - 1);
            if (right != null) {
                Group old = right.getValue();
                change = change.subtract(old.inferred(span));
                if (old.rate() == null) unpricedGroups -= span;
            }
            if (current.rate() == null) unpricedGroups += span - 1;
            groups.put(n, current);
            touch(gift.raw().receivedAt());

            BigDecimal amount = observedValue(value);
            observed = observed.add(amount);
            inferred = inferred.add(change);
            var first = groups.firstEntry();
            BigDecimal prefix = first.getValue().inferred(first.getKey() - 1);
            var snapshot = new Snapshot(key, size, first.getKey(), groups.lastKey(), groups.size(),
                    observed, prefix, inferred.subtract(prefix), Math.multiplyExact(unpricedGroups, size));
            return new Result(quantityDelta, value, snapshot, amount.add(change));
        }
    }

    private final int capacity;
    private final Map<HuyaMessageKey, Receipt> receipts = new HashMap<>();
    private final Map<Key, Combo> combos = new HashMap<>();
    private Instant watermark = Instant.MIN;

    /**
     * @param capacity maximum retained distinct receipts, including standalone gifts.
     *                 On exhaustion new receipts return PENDING / TRACKER_FULL.
     * @throws IllegalArgumentException for a nonpositive capacity
     */
    public HuyaGiftComboTracker(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
    }

    /** @return number of retained receipt keys */
    public synchronized int size() { return receipts.size(); }

    /**
     * Forget standalone receipts and entire combos last observed strictly before a committed
     * boundary. Supply a boundary only when earlier combos can no longer receive new groups.
     * Subsequent observations with earlier timestamps are rejected. Cross-window duplicates
     * with fresh timestamps still require durable business-key checks.
     * @param before earliest timestamp still accepted
     * @return number of receipt keys released
     * @throws IllegalArgumentException if the boundary would move backwards
     */
    public synchronized int discardBefore(Instant before) {
        if (before.isBefore(watermark)) throw new IllegalArgumentException("watermark cannot move backwards");
        watermark = before;
        int old = receipts.size();
        combos.values().removeIf(combo -> combo.latest.isBefore(before));
        receipts.values().removeIf(r -> r.key() == null ? r.at().isBefore(before) : !combos.containsKey(r.key()));
        return old - receipts.size();
    }

    /**
     * @param gift inbound typed observation
     * @param target verified recipient UID
     * @return incremental quantity, receipt valuation and optional combo state
     */
    public Result accept(HuyaEvent.Gift gift, String target) {
        return accept(gift, target, Set.of());
    }

    /**
     * Applies the same recipient and price checks as {@link HuyaValuation#evaluate}.
     * A rejected observation never advances the maximum or consumes capacity.
     * A change in group size quarantines that combo until its state is discarded.
     * Reconcile its earlier estimates before using the totals.
     * @param gift inbound typed observation
     * @param target verified recipient UID
     * @param inputGiftIds additional excluded gameplay inputs at observation time
     * @return incremental result; retain pending or conflicting evidence for review
     */
    public synchronized Result accept(HuyaEvent.Gift gift, String target, Set<String> inputGiftIds) {
        var value = HuyaValuation.evaluate(gift, target, inputGiftIds);
        if (value.reason() == OTHER_PRESENTER || value.reason() == NOT_APPLICABLE
                || value.reason() == MISSING_IDENTITY) return new Result(0, value);
        var id = gift.businessKey();
        String digest = gift.message().payloadSha256();
        if (id == null || digest == null || digest.isBlank()) return pending(UNSTABLE_ID);
        Instant at = gift.raw().receivedAt();
        if (at.isBefore(watermark)) return pending(BEFORE_WATERMARK);
        var previous = receipts.get(id);
        if (previous != null) return repeated(previous.digest(), digest);
        if (value.status() == PENDING) return new Result(0, value);
        if (gift.count() == null || gift.count() <= 0) return pending(INVALID_COMBO);
        if (!gift.hasCombo()) {
            if (receipts.size() >= capacity) return pending(TRACKER_FULL);
            receipts.put(id, new Receipt(digest, at, null));
            return new Result(gift.count(), value);
        }
        return acceptGroup(gift, value, id);
    }

    private Result acceptGroup(HuyaEvent.Gift gift, HuyaValuation value, HuyaMessageKey id) {
        if (gift.roomId() == null || gift.roomId().isBlank() || gift.senderUid() == null
                || gift.senderUid().isBlank() || "0".equals(gift.senderUid())
                || gift.giftId() == null || gift.giftId() <= 0) return pending(MISSING_IDENTITY);
        if (gift.group() == null || gift.group() <= 0 || !gift.count().equals(gift.countByGroup())) {
            return pending(INVALID_COMBO);
        }
        var key = new Key(gift.roomId(), gift.presenterUid(), gift.senderUid(), gift.giftId(), gift.comboSequenceId());
        var combo = combos.get(key);
        long group = gift.group();
        String digest = gift.message().payloadSha256();
        if (combo != null) {
            if (combo.sizeConflict || combo.size != gift.countByGroup()) {
                // A future jump must not silently re-create a rejected group with the old size.
                combo.sizeConflict = true;
                combo.touch(gift.raw().receivedAt());
                return pending(GROUP_SIZE_CHANGED);
            }
            Group prior = combo.groups.get(group);
            if (prior != null) return repeated(prior.digest(), digest);
        }
        if (receipts.size() >= capacity) return pending(TRACKER_FULL);
        long delta;
        try {
            long total = Math.multiplyExact(group, gift.countByGroup());
            long previous = combo == null ? 0 : Math.multiplyExact(combo.groups.lastKey(), combo.size);
            delta = Math.max(0, total - previous);
        } catch (ArithmeticException overflow) {
            return pending(QUANTITY_OVERFLOW);
        }
        if (combo == null) {
            combo = new Combo(gift);
            combos.put(key, combo);
        }
        var result = combo.add(key, gift, value, delta);
        receipts.put(id, new Receipt(digest, gift.raw().receivedAt(), key));
        return result;
    }

    private static Result repeated(String first, String current) {
        return first.equals(current) ? new Result(0, new HuyaValuation(EXCLUDED, null, DUPLICATE))
                : pending(RECEIPT_CONFLICT);
    }

    private static Result pending(HuyaValuation.Reason reason) {
        return new Result(0, new HuyaValuation(PENDING, null, reason));
    }
}
