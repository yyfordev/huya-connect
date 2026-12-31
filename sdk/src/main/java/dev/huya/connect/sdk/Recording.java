package dev.huya.connect.sdk;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Append-only UTF-8 NDJSON recorder for one session. Prefer {@link HuyaClient.Builder#recording}
 * for automatic recording. Raw rows are flushed before derived rows. A flush is not a durability guarantee.
 * Files may contain personal information. Do not publish unreviewed recordings.
 */
public final class Recording implements AutoCloseable {
    static final String SUMMARY = "recording-summary.json";
    // Both top-level events and nested business messages refer to the raw row by sequence.
    @JsonIgnoreProperties("raw")
    private interface WithoutRaw { }

    private final ObjectMapper json = new ObjectMapper()
            .disable(SerializationFeature.FLUSH_AFTER_WRITE_VALUE)
            .addMixIn(HuyaEvent.class, WithoutRaw.class);
    private final Path directory;
    private final long segmentLimit;
    private final JsonGenerator events;
    private JsonGenerator raw;
    private int segment;
    private long size, frames, rawBytes;
    private boolean closed;

    /**
     * Opens a recorder with a 64 MiB raw segment target.
     * @param directory a new or empty directory
     * @throws IOException if the directory is not empty or cannot be written
     */
    public Recording(Path directory) throws IOException { this(directory, 64L * 1024 * 1024); }
    /**
     * Rotates before the next whole row would exceed the target. A single larger row stays intact.
     * @param directory a new or empty directory
     * @param segmentLimit positive raw segment target in bytes
     * @throws IOException if the directory is not empty or cannot be written
     * @throws IllegalArgumentException for a nonpositive limit
     */
    public Recording(Path directory, long segmentLimit) throws IOException {
        if (segmentLimit <= 0) throw new IllegalArgumentException("Segment limit must be positive");
        Files.createDirectories(directory);
        try (var paths = Files.list(directory)) {
            if (paths.findAny().isPresent()) throw new IOException("Recording directory must be empty");
        }
        this.directory = directory; this.segmentLimit = segmentLimit;
        events = writer("events.ndjson");
        try { open(); } catch (IOException e) { events.close(); throw e; }
    }
    private JsonGenerator writer(String name) throws IOException {
        var out = Files.newOutputStream(directory.resolve(name), StandardOpenOption.CREATE_NEW);
        try { return json.createGenerator(out).setRootValueSeparator(null); }
        catch (IOException | RuntimeException e) { out.close(); throw e; }
    }
    private void open() throws IOException {
        raw = writer(String.format("raw-%04d.ndjson", ++segment));
        size = 0;
    }
    /**
     * Appends a raw row with its byte length and SHA-256. Manual callers must start at sequence 1
     * and preserve ascending sequence order within one session and room.
     * @param frame message to record before any derived events
     * @throws IOException on a write failure, closed recorder or excessive payload
     */
    public synchronized void recordRaw(RawFrame frame) throws IOException {
        if (frame.base64().length() > RawFrame.MAX_BASE64_CHARS) throw new IOException("Recording payload limit");
        recordRaw(frame, frame.payload(), null);
    }
    long rawBytes() { return rawBytes; }
    long frames() { return frames; }
    synchronized String recordRaw(RawFrame frame, byte[] payload, Long catalogSequence) throws IOException {
        if (closed) throw new IOException("Recording closed");
        if (payload.length > RawFrame.MAX_PAYLOAD_BYTES) throw new IOException("Recording payload limit");
        String hash = sha256(payload);
        // Measure just the escaped metadata. A valid Base64 character is exactly one unescaped UTF-8 byte.
        ObjectNode row = json.createObjectNode().put("roomId", frame.roomId()).put("sessionId", frame.sessionId())
                .put("connectionId", frame.connectionId()).put("sequence", frame.sequence())
                .put("receivedAt", frame.receivedAt().toString()).put("direction", frame.direction())
                .put("frameType", frame.frameType()).put("byteLength", payload.length)
                .put("base64", "").put("sha256", hash).put("formatVersion", 1);
        // Pin the previously accepted catalog before decoding this frame, even when a late reply is on disk.
        if (catalogSequence != null) row.put("catalogSequence", catalogSequence);
        long bytes = json.writeValueAsBytes(row).length + (long) frame.base64().length() + 1;
        if (size > 0 && size + bytes > segmentLimit) { raw.close(); open(); }
        row.put("base64", frame.base64());
        raw.writeTree(row);
        raw.writeRaw('\n');
        raw.flush();
        size += bytes; rawBytes += bytes; frames++;
        return hash;
    }
    /**
     * Writes a derived event referencing its original frame. Does not write the raw frame itself.
     * @param event event associated with a previously recorded frame
     * @throws IOException on a write failure or closed recorder
     */
    public synchronized void recordEvent(HuyaEvent event) throws IOException {
        if (closed) throw new IOException("Recording closed");
        RawFrame frame = event.raw();
        events.writeStartObject();
        events.writeStringField("type", event.getClass().getSimpleName());
        events.writeNumberField("rawSequence", frame.sequence());
        if (event.itemIndex() >= 0) events.writeNumberField("itemIndex", event.itemIndex());
        events.writeStringField("sessionId", frame.sessionId());
        events.writeStringField("connectionId", frame.connectionId());
        events.writeStringField("receivedAt", frame.receivedAt().toString());
        events.writeStringField("roomId", frame.roomId());
        events.writeStringField("direction", frame.direction());
        events.writeObjectField("event", event);
        events.writeEndObject();
        events.writeRaw(System.lineSeparator());
        events.flush();
    }
    static String sha256(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    /**
     * Closes the recording streams once and writes the final segment and frame counts.
     * @throws IOException if closing the streams or writing the summary fails
     */
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try { raw.close(); } finally { events.close(); }
        // A per-row checksum alone cannot detect the loss of the last segment or a complete final row.
        ObjectNode summary = json.createObjectNode().put("segments", segment).put("frames", frames);
        Files.writeString(directory.resolve(SUMMARY), summary.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
}
