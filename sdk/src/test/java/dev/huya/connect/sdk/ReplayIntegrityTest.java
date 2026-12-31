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

class ReplayIntegrityTest {
    @TempDir Path directory;
    private final List<Long> seen = new ArrayList<>();
    private final HuyaListener listener = new HuyaListener() {
        @Override public void onRawFrame(RawFrame raw) { seen.add(raw.sequence()); }
    };

    private static RawFrame frame(long sequence) {
        return new RawFrame("123", "session", "c" + sequence, sequence, Instant.EPOCH,
                "in", "BinaryWebSocketFrame", "DA==");
    }
    private static String row(long n) {
        return "{\"roomId\":\"123\",\"sequence\":" + n + ",\"receivedAt\":\"1970-01-01T00:00:00Z\","
                + "\"byteLength\":1,\"base64\":\"DA==\"}\n";
    }
    private void write(String file, String content) throws IOException {
        Files.writeString(directory.resolve("raw-" + file + ".ndjson"), content);
    }
    @Test void recordedLargeBinarySurvivesBase64ExpansionAndStillUsesProtocolLimits() throws Exception {
        byte[] payload = new byte[Jce.MAX_BYTES + 1];
        payload[payload.length - 1] = 42;
        var frame = ProtocolTest.raw(payload);
        try (Recording recording = new Recording(directory)) { recording.recordRaw(frame); }
        List<HuyaEvent> events = new ArrayList<>();
        assertEquals(1, Replay.read(directory, new HuyaListener() {
            @Override public void onRawFrame(RawFrame raw) { assertArrayEquals(payload, raw.payload()); }
            @Override public void onEvent(HuyaEvent event) { events.add(event); }
        }));
        assertEquals("JCE byte limit", assertInstanceOf(HuyaEvent.DecodeError.class, events.get(0)).reason());
    }
    @Test void numericOrderDoesNotDependOnPaddingAndConnectionChangesAreAllowed() throws Exception {
        try (Recording recording = new Recording(directory, 1)) {
            recording.recordRaw(frame(1));
            recording.recordRaw(frame(2));
        }
        Files.move(directory.resolve("raw-0001.ndjson"), directory.resolve("raw-1.ndjson"));
        assertEquals(2, Replay.read(directory, listener));
        assertEquals(List.of(1L, 2L), seen);
    }
    @Test void missingOrDuplicateSegmentFailsBeforeDeliveringAnything() throws Exception {
        write("0001", row(1));
        write("0003", row(2));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
        write("0002", row(2));
        write("2", row(2));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
        assertTrue(seen.isEmpty());
    }
    @Test void missingFirstOrEmptyInteriorSegmentAndOverflowAreReported() throws Exception {
        write("0002", row(1));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
        write("0001", "");
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
        write("0001", row(1));
        write("0002", row(2));
        write("999999999999999999999999", row(3));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
    }
    @Test void rejectsGapsDuplicatesResetsAndNonIntegralSequencesAtTheOffendingRow() throws Exception {
        write("0001", row(1));
        for (String bad : List.of(row(1), row(0), row(3), row(2).replace("2,", "2.5,"),
                row(2).replace("\"sequence\":2,", ""), row(2).replace("2,", "\"2\","))) {
            seen.clear();
            write("0002", bad);
            IOException error = assertThrows(IOException.class, () -> Replay.read(directory, listener));
            assertTrue(error.getMessage().contains("raw-0002.ndjson"), error.getMessage());
            assertEquals(List.of(1L), seen);
        }
        write("0001", row(2));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
    }
    @Test void cleanCloseDetectsLostLastSegmentOrTruncatedLastRow() throws Exception {
        try (Recording recording = new Recording(directory, 1)) {
            recording.recordRaw(frame(1));
            recording.recordRaw(frame(2));
        }
        Files.delete(directory.resolve("raw-0002.ndjson"));
        assertThrows(IOException.class, () -> Replay.read(directory, listener));
        Path second = directory.resolve("one-segment");
        try (Recording recording = new Recording(second)) {
            recording.recordRaw(frame(1));
            recording.recordRaw(frame(2));
        }
        var raw = second.resolve("raw-0001.ndjson");
        Files.writeString(raw, Files.readAllLines(raw).get(0) + "\n");
        assertThrows(IOException.class, () -> Replay.read(second, listener));
    }
    @Test void realEmptyRecordingIsAllowed() throws Exception {
        try (Recording ignored = new Recording(directory)) { }
        assertEquals(0, Replay.read(directory, listener));
    }
    @Test void cannotSpliceSessionsRoomsOrDeleteRequiredSdkEvidence() throws Exception {
        var json = new ObjectMapper();
        try (Recording recording = new Recording(directory)) {
            recording.recordRaw(frame(1));
            recording.recordRaw(frame(2));
        }
        var rows = Files.readAllLines(directory.resolve("raw-0001.ndjson"));
        for (String name : List.of("roomId", "sessionId", "sha256", "byteLength", "base64")) {
            var bad = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(rows.get(1));
            if (name.endsWith("Id")) bad.put(name, "other"); else bad.remove(name);
            write("0001", rows.get(0) + "\n" + bad + "\n");
            assertThrows(IOException.class, () -> Replay.read(directory, listener), name);
        }
    }
}
