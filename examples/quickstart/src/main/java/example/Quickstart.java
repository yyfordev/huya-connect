package example;

import dev.huya.connect.sdk.*;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static dev.huya.connect.sdk.Jce.*;

/** Exercise a two-item recording without a network connection or any real viewer data. */
public final class Quickstart implements HuyaListener {
    private final List<HuyaPosition> items = new ArrayList<>();
    private final HuyaGiftComboTracker combos = new HuyaGiftComboTracker(16);

    @Override public void onGift(HuyaEvent.Gift gift) {
        if (!"123".equals(gift.presenterUid()) || gift.payTotalRaw() != 200L
                || gift.businessKey() == null || gift.message().payloadSha256().length() != 64)
            throw new IllegalStateException("Unexpected gift");
        var result = combos.accept(gift, "123");
        if (result.valuation().reason() != HuyaValuation.Reason.GAMEPLAY_INPUT
                || result.quantityDelta() != 6 || result.valueDeltaYuan().signum() != 0)
            throw new IllegalStateException("Unexpected gameplay value");
        items.add(gift.position());
        System.out.println("Gift index=" + gift.itemIndex() + " raw=" + gift.payTotalRaw());
    }

    @Override public void onGuardian(HuyaEvent.Guardian guardian) {
        // This fixture assumes a verified standard tariff. A real application supplies the evidence.
        var proof = HuyaMembershipEvidence.forNotice(guardian, HuyaMembershipEvidence.GuardianRate.STANDARD);
        var decision = HuyaValuation.evaluateMembership(guardian, "123", proof);
        if (decision.status() != HuyaValuation.Status.ELIGIBLE
                || decision.valueYuan().compareTo(new BigDecimal("2628")) != 0)
            throw new IllegalStateException("Unexpected guardian");
        items.add(guardian.position());
        System.out.println("Guardian index=" + guardian.itemIndex() + " standard=" + decision.valueYuan());
    }

    @Override public void onDecodeError(HuyaEvent.DecodeError error) {
        throw new IllegalStateException("Failed at " + error.position());
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("huya-quickstart-");
        try {
            try (Recording out = new Recording(dir)) {
                out.recordRaw(fixture());
            }
            var first = new Quickstart();
            if (Replay.read(dir, first) != 1 || !first.items.equals(List.of(
                    new HuyaPosition("sample", 1, 0), new HuyaPosition("sample", 1, 1))))
                throw new IllegalStateException("Incomplete frame");
            // Simulate a transaction committed only through the first item.
            var resumed = new Quickstart();
            Replay.readAfter(dir, first.items.get(0), resumed);
            if (!resumed.items.equals(List.of(first.items.get(1))))
                throw new IllegalStateException("Unexpected recovery position");
            System.out.println("OK frames=1 items=2 resumed=1");
        } finally {
            for (String name : List.of("raw-0001.ndjson", "events.ndjson", "recording-summary.json"))
                Files.deleteIfExists(dir.resolve(name));
            Files.delete(dir);
        }
    }

    private static RawFrame fixture() {
        byte[] gift = concat(integer(0, 21499), integer(2, 2), integer(3, 123), integer(4, 456),
                integer(8, 2), integer(9, 3), string(20, "demo"), integer(39, 77), integer(41, 200));
        byte[] guard = concat(integer(0, 123), integer(3, 456), integer(5, 0), integer(6, 60),
                integer(11, 2), integer(17, 2));
        byte[] batch = concat(string(0, "chat:123"), head(1, 9), integer(0, 2),
                item(6501, 101, gift), item(1020001, 102, guard));
        byte[] frame = concat(integer(0, 22), blob(1, batch), integer(2, 0));
        return new RawFrame("789", "sample", "connection", 1, Instant.EPOCH, "in",
                "BinaryWebSocketFrame", Base64.getEncoder().encodeToString(frame));
    }

    private static byte[] item(long uri, long id, byte[] data) {
        return concat(head(0, 10), integer(0, uri), blob(1, data), integer(2, id), head(0, 11));
    }
}
