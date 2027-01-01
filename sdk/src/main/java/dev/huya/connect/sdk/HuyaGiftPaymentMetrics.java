package dev.huya.connect.sdk;

import java.util.HashMap;
import java.util.Map;

/**
 * Immutable counts of inbound gift observations before filtering or deduplication.
 * A positive amount can still belong to an excluded gameplay input.
 * @param byPayType counts for observed protocol codes 0, 2, 7, 8, 10 and 11, including empty buckets
 * @param missingPayType gifts without a payment code
 * @param unknownPayType gifts with any other code, combined to bound memory use
 * @param lastUnknownPayType most recent unrecognized code, or null
 * @param unexpectedCombinations positive totals on code 0 or zero totals on codes 2, 7, 10 or 11
 */
public record HuyaGiftPaymentMetrics(Map<Long, Counts> byPayType, Counts missingPayType,
        Counts unknownPayType, Long lastUnknownPayType, long unexpectedCombinations) {
    /**
     * Copies the payment buckets to keep this snapshot independent of later updates.
     * @param byPayType counts indexed by observed payment code
     * @param missingPayType counts without a payment code
     * @param unknownPayType combined counts for unrecognized codes
     * @param lastUnknownPayType last unrecognized code, or null if none
     * @param unexpectedCombinations count of unexpected code and amount combinations
     */
    public HuyaGiftPaymentMetrics {
        byPayType = Map.copyOf(byPayType);
    }

    /**
     * Broadcast counts by the sign and presence of the original total.
     * @param positive positive totals
     * @param zero explicit zero totals
     * @param missing absent totals
     * @param negative negative totals
     */
    public record Counts(long positive, long zero, long missing, long negative) {
        /** @return all gift observations in this bucket */
        public long total() { return positive + zero + missing + negative; }
    }

    /**
     * Standalone listener for offline replay. Feed each typed gift once when combining listeners.
     * Live clients maintain their own tracker, available via {@link HuyaClient#giftPaymentMetrics()}.
     */
    public static final class Tracker implements HuyaListener {
        private final Map<Long, Bucket> byType = Map.of(
                0L, new Bucket(), 2L, new Bucket(), 7L, new Bucket(),
                8L, new Bucket(), 10L, new Bucket(), 11L, new Bucket());
        private final Bucket missing = new Bucket();
        private final Bucket unknown = new Bucket();
        private Long lastUnknown;
        private long unexpected;

        /** Creates empty counters without retaining any messages or viewer identifiers. */
        public Tracker() { }

        /** @param gift decoded gift observation, ignored for outgoing frames */
        @Override public synchronized void onGift(HuyaEvent.Gift gift) {
            if (!"in".equals(gift.raw().direction())) return;
            Long type = gift.payTypeRaw();
            Long amount = gift.payTotalRaw();
            Bucket bucket = type == null ? missing : byType.getOrDefault(type, unknown);
            if (bucket == unknown) lastUnknown = type;
            if (amount == null) {
                bucket.missing++;
            } else if (amount < 0) {
                bucket.negative++;
            } else if (amount == 0) {
                bucket.zero++;
                // Codes 0 and 8 both have zero broadcasts in the observed data.
                if (type != null && bucket != unknown && type != 0 && type != 8) unexpected++;
            } else {
                bucket.positive++;
                if (Long.valueOf(0).equals(type)) unexpected++;
            }
        }

        /** @return a point-in-time snapshot without resetting the counters */
        public synchronized HuyaGiftPaymentMetrics snapshot() {
            var counts = new HashMap<Long, Counts>();
            byType.forEach((type, bucket) -> counts.put(type, bucket.snapshot()));
            return new HuyaGiftPaymentMetrics(counts, missing.snapshot(), unknown.snapshot(), lastUnknown, unexpected);
        }

        private static final class Bucket {
            long positive, zero, missing, negative;
            Counts snapshot() { return new Counts(positive, zero, missing, negative); }
        }
    }
}
