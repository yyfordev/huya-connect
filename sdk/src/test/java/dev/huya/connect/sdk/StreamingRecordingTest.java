package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StreamingRecordingTest {
    @TempDir Path directory;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static RawFrame frame(long sequence) {
        return new RawFrame("123", "雪\"☀", "🎵\\test", sequence, Instant.EPOCH,
                "in", "BinaryWebSocketFrame", "DA==");
    }
    @Test void rotationUsesExactEscapedUtf8BytesAndNeverSplitsARow() throws Exception {
        var one = directory.resolve("single");
        try (Recording rec = new Recording(one)) { rec.recordRaw(frame(1)); }
        long bytes = Files.size(one.resolve("raw-0001.ndjson"));
        for (int delta : List.of(0, -1)) {
            Path dir = directory.resolve("rotation" + delta);
            try (Recording rec = new Recording(dir, 2 * bytes + delta)) {
                rec.recordRaw(frame(1));
                rec.recordRaw(frame(2));
            }
            assertEquals(delta < 0, Files.exists(dir.resolve("raw-0002.ndjson")));
            var frames = new ArrayList<RawFrame>();
            Replay.read(dir, new HuyaListener() {
                @Override public void onRawFrame(RawFrame raw) { frames.add(raw); }
            });
            assertEquals(List.of(frame(1), frame(2)), frames);
        }
    }
    @Test void streamedEventShapeExcludesBothRawReferencesAndPreservesNestedFields() throws Exception {
        var frame = ProtocolTest.raw(ProtocolTest.v1(6501, 17, Jce.concat(Jce.integer(0, 7),
                Jce.string(20, "礼物🎵"), Jce.integer(41, 13))));
        try (Recording rec = new Recording(directory)) {
            rec.recordRaw(frame);
            for (var event : Protocol.decode(frame)) rec.recordEvent(event);
            var lines = Files.readAllLines(directory.resolve("events.ndjson"));
            assertEquals(3, lines.size());
            for (var line : lines) {
                var row = JSON.readTree(line);
                assertEquals(1, row.path("rawSequence").longValue());
                assertEquals("session", row.path("sessionId").asText());
                assertTrue(row.findValues("raw").isEmpty());
                assertTrue(row.findValues("base64").isEmpty());
            }
            var gift = JSON.readTree(lines.get(2));
            assertEquals("Gift", gift.path("type").asText());
            assertEquals("礼物🎵", gift.path("event").path("giftName").asText());
            assertEquals(13, gift.path("event").path("payTotalRaw").asInt());
            assertEquals("17", gift.path("event").path("message").path("messageId").asText());
        }
    }
    @Test void strictNdjsonRejectsDuplicatesTrailingContentAndBrokenRecordsBeforeDelivery() throws Exception {
        String line = "{\"base64\":\"DA==\",\"sequence\":1,\"roomId\":\"123\",\"receivedAt\":\"1970-01-01T00:00:00Z\"}";
        Path raw = directory.resolve("raw-0001.ndjson");
        Files.writeString(raw, line + "\r\n" + line.replace(":1,", ":2,"));
        assertEquals(2, Replay.read(directory, new HuyaListener() {}));
        for (String bad : List.of(line + " {}", line + "!", line.replace("DA==", "D A=="),
                line.replace(":1,", ":1,\"sequence\":1,"), line.replace(":1,", ":1,\n"),
                line.substring(0, line.length()-1), "\n" + line, line + "\n", " ")) {
            Files.writeString(raw, bad + "\n");
            assertThrows(IOException.class, () -> Replay.read(directory, new HuyaListener() {
                @Override public void onRawFrame(RawFrame f) { fail("Invalid frame delivered"); }
            }));
        }
    }
    @Test void legacyBase64FirstPreservesPaddingAndEscapedJsonCharacters() throws Exception {
        Path path = directory.resolve("raw-0001.ndjson");
        for (String encoded : List.of("/w==", "/w", "\\/w==", "", "AAECAwQ=")) {
            Files.writeString(path, "{\"base64\":\"" + encoded + "\",\"sequence\":1,\"roomId\":\"1\","
                    + "\"receivedAt\":\"1970-01-01T00:00:00Z\"}\n");
            assertEquals(1, Replay.read(directory, new HuyaListener() {
                @Override public void onRawFrame(RawFrame raw) { assertEquals(encoded.replace("\\/", "/"), raw.base64()); }
            }));
        }
    }
    @Test void multipleLargeFramesRespectHashAndSizeRegardlessOfFieldOrder() throws Exception {
        var data = new byte[128 * 1024 + 1];
        new java.util.Random(2026).nextBytes(data);
        String encoded = java.util.Base64.getEncoder().encodeToString(data);
        var line = JSON.createObjectNode().put("base64", encoded).put("byteLength", data.length)
                .put("roomId", "123").put("sequence", 1).put("receivedAt", Instant.EPOCH.toString())
                .put("sha256", Recording.sha256(data));
        var raw = directory.resolve("raw-0001.ndjson");
        Files.writeString(raw, line.toString() + "\n" + line.put("sequence", 2) + "\n");
        assertEquals(2, Replay.read(directory, new HuyaListener() {
            @Override public void onRawFrame(RawFrame frame) { assertEquals(encoded, frame.base64()); }
        }));
        for (var bad : List.of(line.deepCopy().put("byteLength", data.length - 1), line.deepCopy().put("sha256", "wrong"))) {
            Files.writeString(raw, bad.put("sequence", 1).toString());
            assertThrows(IOException.class, () -> Replay.read(directory, new HuyaListener() {
                @Override public void onRawFrame(RawFrame frame) { fail("Bad frame reached listener"); }
            }));
        }
    }
    @Test void modifyingReturnedArraysCannotChangeDecodedEventsOrRecordedData() throws Exception {
        var frame = ProtocolTest.raw(ProtocolTest.v1(6501, 1, Jce.integer(41, 88)));
        try (Recording rec = new Recording(directory)) { rec.recordRaw(frame); }
        List<HuyaEvent> events = new ArrayList<>();
        Replay.read(directory, new HuyaListener() {
            @Override public void onRawFrame(RawFrame raw) { java.util.Arrays.fill(raw.payload(), (byte)0); }
            @Override public void onEvent(HuyaEvent event) { events.add(event); }
        });
        assertEquals(Protocol.decode(frame), events);
    }
}
