/**
 * Anonymous, read-only Huya room observations for Java 17.
 *
 * <h2>Live collection</h2>
 * Create a {@link dev.huya.connect.sdk.HuyaClient} per room. Pass a verified presenter UID
 * for a fixed target, particularly when the room may be offline. Keep the client open until
 * the application is ready to stop. Only the first registration is awaited by {@code start()}.
 * <pre>{@code
 * var listener = new HuyaListener() {
 *     @Override public void onGift(HuyaEvent.Gift gift) {
 *         System.out.println(gift.position());
 *     }
 * };
 * try (var client = HuyaClient.builder(roomId).presenterUid(uid).listener(listener).build()) {
 *     client.start().get(60, java.util.concurrent.TimeUnit.SECONDS);
 *     var result = client.refreshGiftCatalog().get(15, java.util.concurrent.TimeUnit.SECONDS);
 *     if (result.successful()) System.out.println(result.value().gifts().size());
 *     // Keep the application running here for continued delivery.
 * }
 * }</pre>
 *
 * <h2>Evidence and recovery</h2>
 * Each push has a generic message and at most one business projection. Count one representation
 * only. A {@link dev.huya.connect.sdk.HuyaPosition} locates an observation within one recording.
 * Use {@link dev.huya.connect.sdk.HuyaMessageKey} for cross-session comparison and
 * {@link dev.huya.connect.sdk.Replay#readAfter} to resume from committed work.
 * {@link dev.huya.connect.sdk.HuyaValuation} provides optional standard values, never proof
 * of a payment or settlement. Use {@link dev.huya.connect.sdk.HuyaMembershipEvidence}
 * with {@link dev.huya.connect.sdk.HuyaValuation#evaluateMembership} for a receipt-specific
 * replacement based on independently matched terms. For single-feed gift aggregation, reuse a bounded
 * {@link dev.huya.connect.sdk.HuyaGiftComboTracker} across callbacks. Apply its signed
 * {@link dev.huya.connect.sdk.HuyaGiftComboTracker.Result#valueDeltaYuan()} even when
 * a late correction has zero quantity delta.
 * Recordings can include personal data. Redact before sharing.
 */
package dev.huya.connect.sdk;
