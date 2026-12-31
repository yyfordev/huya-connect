package dev.huya.connect.sdk;

import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.huya.connect.sdk.Jce.*;

/** Offline test driver for tests/sdk-resources.ps1. One case per JVM, fixed synthetic contents. */
public final class ResourceProbe {
    private static final com.sun.management.OperatingSystemMXBean OS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static long start, cpu, collections;
    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(b -> b.getCollectionCount()).sum();
    }
    private static void begin() {
        collections = collections();
        cpu = OS.getProcessCpuTime();
        start = System.nanoTime();
    }
    private static void finish(boolean drainCallback) throws InterruptedException {
        long elapsed = System.nanoTime() - start;
        long consumed = OS.getProcessCpuTime() - cpu;
        long gcs = collections() - collections;
        if (drainCallback) Thread.sleep(150);
        System.gc();
        long retained = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        System.out.println(elapsed / 1_000_000 + "," + consumed / 1_000_000 + "," + gcs + "," + retained);
    }
    private static byte[] firstChunk(int bytes, int length) {
        return ByteBuffer.allocate(length).put((byte) 0).put((byte) 21)
                .put((byte) 0x1d).put((byte) 0).put((byte) 2).putInt(bytes - 9).array();
    }
    private static void record(Path dir, int bytes, int count) throws Exception {
        String encoded = Base64.getEncoder().encodeToString(firstChunk(bytes, bytes));
        try (Recording recording = new Recording(dir)) {
            for (int i = 1; i <= count; i++) {
                var raw = new RawFrame("123", "session", "connection", i, Instant.EPOCH, "in", "BinaryWebSocketFrame", encoded);
                recording.recordRaw(raw);
                for (var event : Protocol.decode(raw)) recording.recordEvent(event);
            }
        }
    }
    private static byte[] giftFrame(int sequence, int expansion) {
        byte[][] items = new byte[5][];
        for (int slot = 0; slot < items.length; slot++) {
            long id = 10_000_000_000L + sequence * 5L + slot;
            var body = concat(integer(0, 1234), string(1, "payment-" + id), integer(2, 2),
                    integer(3, 123), integer(4, 456), string(5, "presenter"), string(6, "viewer"),
                    integer(8, 2), integer(9, slot + 1), string(14, "avatar"),
                    string(17, "x".repeat(expansion / 5 + (slot < expansion % 5 ? 1 : 0))),
                    string(20, "gift"), integer(24, 123), integer(25, 123), integer(27, 7),
                    integer(32, 1), integer(39, 123456L + sequence), integer(41, 200));
            items[slot] = concat(head(0, 10), integer(0, 6501), blob(1, body), integer(2, id), head(0, 11));
        }
        return Protocol.command(22, concat(string(0, "chat:123"), head(1, 9), integer(0, 5), concat(items)), 0);
    }
    private static void gifts(Path dir, int bytes, int count) throws Exception {
        int expansion = 3000 + bytes - giftFrame(1, 3000).length;
        long decoded = 0;
        try (Recording recording = new Recording(dir)) {
            for (int i = 1; i <= count; i++) {
                byte[] packet = giftFrame(i, expansion);
                if (packet.length != bytes) throw new AssertionError("Unexpected batch size");
                var raw = new RawFrame("123", "session", "connection", i, Instant.EPOCH, "in",
                        "BinaryWebSocketFrame", Base64.getEncoder().encodeToString(packet));
                recording.recordRaw(raw);
                for (var event : Protocol.decode(raw)) {
                    if (event instanceof HuyaEvent.Gift) decoded++;
                    recording.recordEvent(event);
                }
            }
        }
        if (decoded != count * 5L) throw new AssertionError("Incomplete gift delivery");
    }
    private static void live(Path dir, int bytes) throws Exception {
        var send = new CountDownLatch(1);
        var received = new CountDownLatch(1);
        try (var server = new LocalWebSocket((peer, n) -> {
            peer.socket.setSoTimeout(30_000);
            peer.read(); peer.read(); peer.ack(1, 0); peer.ack(2, 0);
            for (int i = 0; i < 5; i++) peer.read();
            if (!send.await(15, TimeUnit.SECONDS)) throw new AssertionError("Client did not register");
            // Send a fragmented message without a second full-size allocation on the fixture side.
            var out = new DataOutputStream(peer.socket.getOutputStream());
            int chunk = 16 * 1024;
            byte[] data = firstChunk(bytes, chunk);
            for (int i = 0; i < bytes; i += chunk) {
                int length = Math.min(chunk, bytes - i);
                out.writeByte((i == 0 ? 2 : 0) | (i + length == bytes ? 128 : 0));
                out.writeByte(126); out.writeShort(length); out.write(data, 0, length);
                if (i == 0) java.util.Arrays.fill(data, (byte) 0);
            }
            out.flush(); peer.consume();
        }); var client = HuyaClient.builder("123").presenterUid("123")
                .transport(List.of(server.uri()), 30_000, 30_000, 60_000)
                .followerEndpoint(URI.create("http://127.0.0.1:1/unused")).recording(dir)
                .listener(new HuyaListener() {
                    @Override public void onEvent(HuyaEvent e) {
                        if (e instanceof HuyaEvent.DecodeError error && "JCE byte limit".equals(error.reason())
                                && e.raw().base64().length() == 4 * ((bytes + 2) / 3)) received.countDown();
                    }
                }).build()) {
            client.start().get(10, TimeUnit.SECONDS);
            begin(); send.countDown();
            if (!received.await(20, TimeUnit.SECONDS) || client.status().state() != HuyaStatus.State.RUNNING)
                throw new AssertionError("Delivery failed: " + client.status() + " " + server.failures);
            // Let the callback task release its references, keeping the connection open.
            finish(true);
            Reference.reachabilityFence(client);
        }
    }
    public static void main(String[] args) throws Exception {
        var dir = Path.of(args[1]);
        int bytes = Integer.parseInt(args[2]), count = Integer.parseInt(args[3]);
        if ("live".equals(args[0])) { live(dir, bytes); return; }
        begin();
        if ("record".equals(args[0])) record(dir, bytes, count);
        else if ("gift-record".equals(args[0])) gifts(dir, bytes, count);
        else if ("gift-replay".equals(args[0]) || "replay".equals(args[0])) {
            long[] gifts = new long[1];
            long frames = Replay.read(dir, new HuyaListener() {
                @Override public void onEvent(HuyaEvent event) {
                    if (event instanceof HuyaEvent.Gift) gifts[0]++;
                }
            });
            if (frames != count) throw new AssertionError("Wrong frame count");
            if ("gift-replay".equals(args[0]) && gifts[0] != 5L * count) throw new AssertionError("Missing gifts");
        } else throw new IllegalArgumentException("Unknown mode");
        finish(false);
    }
}
