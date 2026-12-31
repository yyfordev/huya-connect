package dev.huya.connect.sdk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ResourceLimitsTest {
    @TempDir Path directory;

    private static HuyaClient.Builder builder(LocalWebSocket server) {
        return HuyaClient.builder("456").presenterUid("123").transport(List.of(server.uri()), 10_000, 5000, 20_000)
                .followerEndpoint(java.net.URI.create("http://127.0.0.1:1/unused"));
    }
    private static void ready(LocalWebSocket.Peer peer) throws Exception {
        peer.read(); peer.read(); peer.ack(1, 0); peer.ack(2, 0);
        for (int i = 0; i < 5; i++) peer.read();
    }
    @Test void builderBoundsAndCopiesLimits() {
        var b = HuyaClient.builder("123");
        assertThrows(IllegalArgumentException.class, () -> b.maxMessageBytes(0));
        assertThrows(IllegalArgumentException.class, () -> b.maxMessageBytes(64 * 1024 * 1024 + 1));
        assertThrows(IllegalArgumentException.class, () -> b.callbackByteCapacity(-1));
        assertThrows(IllegalArgumentException.class, () -> b.callbackByteCapacity(0));
        assertSame(b, b.maxMessageBytes(64 * 1024 * 1024).callbackByteCapacity(Long.MAX_VALUE));
    }
    @Test void fragmentedDirectBuffersAreExactAndReleasedAfterSuccessOrOverflow() {
        int limit = 1024 * 1024;
        var buffer = new MessageBuffer(limit);
        var direct = ByteBuffer.allocateDirect(limit - 1);
        direct.put(0, (byte) 11);
        assertNull(buffer.append(direct, false));
        assertEquals(0, direct.remaining());
        var result = buffer.append(ByteBuffer.wrap(new byte[]{22}), true);
        assertEquals(limit, result.length);
        assertEquals(11, result[0]); assertEquals(22, result[limit - 1]);
        assertEquals(0, buffer.retainedBytes());
        assertNull(buffer.append(ByteBuffer.allocate(limit), false));
        assertThrows(IllegalStateException.class, () -> buffer.append(ByteBuffer.allocate(1), true));
        assertEquals(0, buffer.retainedBytes());
        assertArrayEquals(new byte[]{33}, buffer.append(ByteBuffer.wrap(new byte[]{33}), true));
        assertArrayEquals(new byte[0], buffer.append(ByteBuffer.allocate(0), true));
    }
    @Test void splitUtf16PairUsesFourBytesAndDisconnectClearsPartialPayload() {
        var buffer = new MessageBuffer(4);
        assertNull(buffer.appendText("\ud83d", false));
        assertArrayEquals("😀".getBytes(StandardCharsets.UTF_8), buffer.appendText("\ude00", true));
        assertEquals(0, buffer.retainedBytes());
        assertNull(buffer.appendText("字", false));
        assertThrows(IllegalStateException.class, () -> buffer.appendText("字", true));
        assertEquals(0, buffer.retainedBytes());
        assertNull(buffer.append(ByteBuffer.allocate(3), false));
        buffer.clear();
        assertArrayEquals(new byte[]{5}, buffer.append(ByteBuffer.wrap(new byte[]{5}), true));
    }
    @Test void inboundLimitCountsActualUtf8AndBinaryAcrossFragmentsAndPreservesRecordings() throws Exception {
        var failed = new CountDownLatch(1);
        var frames = new CopyOnWriteArrayList<RawFrame>();
        var bytes = "字😀".getBytes(StandardCharsets.UTF_8);
        try (var ws = new LocalWebSocket((peer, n) -> {
            // Even the registration ACK exceeds this test's tiny budget.
            peer.read(); peer.read();
            peer.fragment(1, false, "字".getBytes(StandardCharsets.UTF_8));
            peer.fragment(0, true, "😀".getBytes(StandardCharsets.UTF_8));
            peer.fragment(2, false, new byte[]{1, 2, 3});
            peer.fragment(0, true, new byte[]{4, 5, 6, 7});
            peer.fragment(2, false, new byte[7]); peer.fragment(0, true, new byte[1]);
            peer.consume();
        })) {
            var options = builder(ws).maxMessageBytes(7).recording(directory).listener(new HuyaListener() {
                @Override public void onRawFrame(RawFrame frame) { frames.add(frame); }
                @Override public void onStatus(HuyaStatus s) { if (s.state() == HuyaStatus.State.FAILED) failed.countDown(); }
            });
            try (var client = options.build()) {
                options.maxMessageBytes(100);
                client.start();
                assertTrue(failed.await(4, TimeUnit.SECONDS), ws.failures.toString());
                assertTrue(client.status().detail().contains("byte limit"));
                assertEquals(1, ws.connections.get());
            }
        }
        var replay = new CopyOnWriteArrayList<RawFrame>();
        Replay.read(directory, new HuyaListener() {
            @Override public void onRawFrame(RawFrame frame) { replay.add(frame); }
        });
        assertEquals(frames, replay);
        assertArrayEquals(bytes, replay.get(replay.size() - 2).payload());
        assertArrayEquals(new byte[]{1,2,3,4,5,6,7}, replay.get(replay.size() - 1).payload());
    }
    @Test void nonAsciiTextOverBudgetFailsWithoutDelivery() throws Exception {
        var failed = new CountDownLatch(1);
        var texts = new AtomicInteger();
        try (var ws = new LocalWebSocket((peer,n) -> {
            peer.read(); peer.read();
            peer.fragment(1, false, "字".getBytes(StandardCharsets.UTF_8));
            peer.fragment(0, true, "😀".getBytes(StandardCharsets.UTF_8));
            peer.consume();
        }); var client = builder(ws).maxMessageBytes(6).listener(new HuyaListener() {
            @Override public void onRawFrame(RawFrame f) { if ("TextWebSocketFrame".equals(f.frameType())) texts.incrementAndGet(); }
            @Override public void onStatus(HuyaStatus s) { if (s.state() == HuyaStatus.State.FAILED) failed.countDown(); }
        }).build()) {
            client.start();
            assertTrue(failed.await(4, TimeUnit.SECONDS));
            assertEquals(0, texts.get());
            assertTrue(client.status().detail().contains("byte limit"));
        }
    }
    @Test void byteBudgetIncludesRunningAndQueuedFramesAndDeliversFailureAfterDraining() throws Exception {
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var delivered = new AtomicInteger();
        int size = 64 * 1024;
        byte[] packet = new byte[size];
        packet[0] = 11; // A single decode error, without creating thousands of synthetic fields.
        try (var ws = new LocalWebSocket((peer,n) -> {
            ready(peer);
            peer.send(packet);
            if (!blocked.await(3, TimeUnit.SECONDS)) throw new AssertionError();
            peer.send(packet); peer.send(packet); peer.consume();
        }); var client = builder(ws).recording(directory).callbackCapacity(100).callbackByteCapacity(2L * size).listener(new HuyaListener() {
            @Override public void onRawFrame(RawFrame frame) {
                if (frame.base64().length() < size) return;
                if (delivered.incrementAndGet() == 1) {
                    blocked.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }
            @Override public void onStatus(HuyaStatus s) { if (s.state() == HuyaStatus.State.FAILED) stopped.countDown(); }
        }).build()) {
            try {
                client.start().get(3, TimeUnit.SECONDS);
                assertTrue(blocked.await(3, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (client.status().state() != HuyaStatus.State.FAILED && System.nanoTime() < deadline) Thread.sleep(5);
                assertEquals(HuyaStatus.State.FAILED, client.status().state());
                assertTrue(client.status().detail().contains("byte"));
                var metrics = client.metrics();
                assertEquals(1, metrics.callbackByteOverflows());
                assertEquals(2L * size, metrics.callbackBytes());
                assertEquals(metrics.callbackByteCapacity(), metrics.peakCallbackBytes());
                assertEquals(1, metrics.callbackQueueSize());
                assertEquals(100, metrics.callbackCapacity());
                assertTrue(metrics.peakCallbackQueueSize() >= 1);
                assertEquals(1, delivered.get());
            } finally { release.countDown(); }
            assertTrue(stopped.await(3, TimeUnit.SECONDS));
            assertEquals(2, delivered.get());
            assertEquals(0, client.metrics().callbackBytes());
            assertEquals(1, ws.connections.get());
        } finally { release.countDown(); }
        var recorded = new AtomicInteger();
        Replay.read(directory, new HuyaListener() {
            @Override public void onRawFrame(RawFrame frame) {
                if (frame.base64().length() >= size) {
                    assertArrayEquals(packet, frame.payload());
                    recorded.incrementAndGet();
                }
            }
        });
        assertEquals(3, recorded.get(), "The frame triggering callback overflow must already be recorded");
    }
    @Test void throwingListenerDoesNotLeakByteReservations() throws Exception {
        var calls = new AtomicInteger();
        var drained = new java.util.concurrent.Semaphore(0);
        var done = new CountDownLatch(1);
        try (var ws = new LocalWebSocket((peer,n) -> {
            ready(peer);
            for (int i = 0; i < 8; i++) {
                peer.send(new byte[4096]);
                if (!drained.tryAcquire(3, TimeUnit.SECONDS)) throw new AssertionError();
            }
            done.countDown(); peer.consume();
        }); var client = builder(ws).callbackByteCapacity(8192).listener(new HuyaListener() {
            @Override public void onRawFrame(RawFrame frame) {
                if (frame.base64().length() > 4096) { calls.incrementAndGet(); throw new IllegalStateException("deliberate"); }
            }
            @Override public void onEvent(HuyaEvent e) { if (e.raw().base64().length() > 4096) drained.release(); }
        }).build()) {
            client.start().get(3, TimeUnit.SECONDS);
            assertTrue(done.await(4, TimeUnit.SECONDS), ws.failures.toString());
            assertEquals(8, calls.get());
            assertEquals(HuyaStatus.State.RUNNING, client.status().state());
        }
    }
}
