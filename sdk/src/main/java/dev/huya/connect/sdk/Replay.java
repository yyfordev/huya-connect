package dev.huya.connect.sdk;

import com.fasterxml.jackson.core.Base64Variants;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Validates and decodes a recording without connecting to the network or modifying the input.
 * Callbacks run on the caller thread. A later validation or callback failure does not undo earlier deliveries.
 */
public final class Replay {
    private static final Pattern SEGMENT = Pattern.compile("raw-(\\d+)\\.ndjson");
    // This is the recording envelope limit. Protocol.decode still applies its smaller JCE limit.
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).streamReadConstraints(
            StreamReadConstraints.builder().maxStringLength(RawFrame.MAX_BASE64_CHARS).maxNestingDepth(8).build()).build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private Replay() { }

    private static List<Path> segments(Path directory) throws IOException {
        var files = new TreeMap<Integer, Path>();
        try (var paths = Files.list(directory)) {
            for (Path file : (Iterable<Path>) paths::iterator) {
                var match = SEGMENT.matcher(file.getFileName().toString());
                if (!match.matches()) continue;
                int index;
                try { index = Integer.parseInt(match.group(1)); }
                catch (NumberFormatException e) { throw new IOException("Invalid segment index: " + file.getFileName(), e); }
                if (files.put(index, file) != null) throw new IOException("Duplicate segment " + index);
            }
        }
        if (files.isEmpty()) throw new IOException("No raw recording segments");
        int expected = 1;
        for (var entry : files.entrySet()) {
            if (entry.getKey() != expected) throw new IOException("Expected segment " + expected + ", found " + entry.getValue().getFileName());
            if (files.size() > 1 && Files.size(entry.getValue()) == 0)
                throw new IOException("Empty segment " + entry.getValue().getFileName());
            expected++;
        }
        return List.copyOf(files.values());
    }

    private static long integer(JsonNode row, String field) throws IOException {
        JsonNode value = row.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw new IOException("Missing or invalid " + field);
        return value.longValue();
    }

    private static long expectedFrames(Path directory, int segments) throws IOException {
        Path file = directory.resolve(Recording.SUMMARY);
        if (Files.notExists(file)) return -1; // Legacy or interrupted session, no proof of final length.
        JsonNode summary;
        try (var input = Files.newInputStream(file)) { summary = JSON.readTree(input); }
        long frames = integer(summary, "frames");
        if (integer(summary, "segments") != segments || frames < 0)
            throw new IOException("Recording summary does not match segment count");
        return frames;
    }

    private record Parsed(RawFrame frame, byte[] payload, String verifiedHash, Long catalogSequence) { }

    /** An old recording only proves observation. A live recording also pins the accepted response. */
    private static final class CatalogCursor {
        String connection;
        HuyaCatalogMatch.View current;
        HuyaEvent.Snapshot previous;
        String previousHash;

        void observed(HuyaEvent.Snapshot snapshot, Parsed row) {
            previous = snapshot;
            previousHash = row.verifiedHash == null ? Recording.sha256(row.payload) : row.verifiedHash;
        }

        HuyaCatalogMatch.View before(Parsed row) throws IOException {
            if (!row.frame.connectionId().equals(connection)) {
                current = null;
                previous = null;
                connection = row.frame.connectionId();
            }
            Long pin = row.catalogSequence;
            if (previous != null && (pin == null || pin == previous.raw().sequence())) {
                try {
                    var catalog = (HuyaRoomInfo.GiftCatalog) RoomQueries.parse(RoomQueries.Kind.GIFTS, previous, null);
                    current = new HuyaCatalogMatch.View(catalog, previous.raw().receivedAt(), previous.raw().sequence(), previousHash);
                } catch (RuntimeException e) {
                    if (pin != null) throw new IOException("Invalid pinned gift catalog", e);
                    // A failed or partial refresh did not replace the last known complete catalog.
                }
            }
            previous = null;
            if (pin != null && pin != (current == null ? 0L : current.sequence()))
                throw new IOException("Gift catalog reference mismatch at frame " + row.frame.sequence());
            return current;
        }
    }

    /** Jackson streams a binary token to this bounded sink without building a UTF-16 copy. */
    private static final class PayloadSink extends OutputStream {
        private final MessageBuffer chunks = new MessageBuffer(RawFrame.MAX_PAYLOAD_BYTES);
        @Override public void write(int b) { write(new byte[]{(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int len) {
            chunks.append(ByteBuffer.wrap(b, off, len), false);
        }
        byte[] read(JsonParser parser) throws IOException {
            parser.readBinaryValue(Base64Variants.MIME_NO_LINEFEEDS.withPaddingAllowed(), this);
            return chunks.append(ByteBuffer.allocate(0), true);
        }
    }

    // Some legacy writers escape '/' in JSON. Only this unusual spelling needs a second
    // look at the token, since Jackson's binary reader also permits interspersed whitespace.
    private static String escapedBase64(Path file, long start, byte[] payload) throws IOException {
        try (var channel = Files.newByteChannel(file)) {
            channel.position(start);
            try (var parser = JSON.createParser(Channels.newInputStream(channel))) {
                if (parser.nextToken() != JsonToken.VALUE_STRING) throw new IOException("Missing Base64 value");
                String encoded = parser.getText();
                if (encoded.length() > RawFrame.MAX_BASE64_CHARS
                        || !java.util.Arrays.equals(payload, Base64.getDecoder().decode(encoded)))
                    throw new IOException("Invalid Base64 value");
                return encoded;
            }
        }
    }
    private static Parsed parse(JsonParser input, long expected, Path file) throws IOException {
        if (!input.hasToken(JsonToken.START_OBJECT)) throw new IOException("Expected a record object");
        String room = null, session = null, connection = null, encoded = null;
        byte[] payload = null;
        String direction = "in", type = "BinaryWebSocketFrame", hash = null;
        Instant received = null;
        long sequence = -1, length = -1;
        Long catalogSequence = null;
        boolean sdk = false;
        while (input.nextToken() != JsonToken.END_OBJECT) {
            if (!input.hasToken(JsonToken.FIELD_NAME)) throw new IOException("Expected recording field");
            String key = input.currentName();
            JsonToken token = input.nextToken();
            switch (key) {
                case "roomId" -> room = input.getValueAsString();
                case "sessionId" -> session = input.getValueAsString();
                case "connectionId" -> connection = input.getValueAsString();
                case "receivedAt" -> received = Instant.parse(input.getText());
                case "direction" -> direction = input.getValueAsString();
                case "frameType" -> type = input.getValueAsString();
                case "sequence", "byteLength", "formatVersion", "catalogSequence" -> {
                    if (token != JsonToken.VALUE_NUMBER_INT) throw new IOException("Invalid " + key);
                    long value = input.getLongValue();
                    if ("sequence".equals(key)) sequence = value;
                    else if ("catalogSequence".equals(key)) catalogSequence = value;
                    else if ("byteLength".equals(key)) {
                        if (value < 0 || value > RawFrame.MAX_PAYLOAD_BYTES) throw new IOException("Invalid byteLength");
                        length = value;
                    } else {
                        if (value != 1) throw new IOException("Unsupported recording version");
                        sdk = true;
                    }
                }
                case "sha256" -> {
                    if (token != JsonToken.VALUE_STRING) throw new IOException("Invalid recording hash");
                    hash = input.getText();
                }
                case "base64" -> {
                    if (token != JsonToken.VALUE_STRING) throw new IOException("Expected a Base64 string");
                    if (length >= 0 && length <= 64 * 1024) {
                        encoded = input.getText();
                    } else {
                        long start = input.currentTokenLocation().getByteOffset();
                        payload = new PayloadSink().read(input);
                        long chars = input.currentLocation().getByteOffset() - start - 2;
                        long padded = 4L * ((payload.length + 2) / 3);
                        long unpadded = (payload.length * 4L + 2) / 3;
                        if (chars == padded || chars == unpadded) {
                            var encoder = Base64.getEncoder();
                            encoded = (chars == padded ? encoder : encoder.withoutPadding()).encodeToString(payload);
                        } else {
                            encoded = escapedBase64(file, start, payload);
                        }
                    }
                }
                default -> input.skipChildren();
            }
        }
        if (sequence != expected) throw new IOException("Expected sequence " + expected + ", found " + sequence);
        if (sdk && (length < 0 || hash == null || session == null || session.isBlank() || connection == null || connection.isBlank()))
            throw new IOException("Incomplete SDK recording");
        if (room == null || room.isBlank() || received == null || direction == null || type == null
                || encoded == null || encoded.length() > RawFrame.MAX_BASE64_CHARS)
            throw new IOException("Missing metadata or invalid recorded payload");
        var raw = new RawFrame(room, session == null ? "legacy" : session, connection == null ? "legacy" : connection,
                sequence, received, direction, type, encoded);
        if (payload == null) payload = raw.payload();
        if (payload.length > RawFrame.MAX_PAYLOAD_BYTES || (length >= 0 && length != payload.length))
            throw new IOException("Recorded byte length mismatch or limit exceeded");
        if (hash != null && !hash.equals(Recording.sha256(payload))) throw new IOException("Recorded SHA-256 mismatch");
        return new Parsed(raw, payload, hash, catalogSequence);
    }

    /**
     * Replays a single complete room recording. Validates segment numbering up front and
     * each row before dispatch. Older sessions without a summary cannot prove that the tail is complete.
     * @param directory directory containing raw segments
     * @param listener synchronous consumer whose exceptions propagate
     * @return number of raw frames delivered
     * @throws IOException for inconsistent recording data or input failure
     */
    public static long read(Path directory, HuyaListener listener) throws IOException {
        return readAfter(directory, null, listener);
    }

    /**
     * Checks the prefix and rebuilds the historical catalog before delivering remaining items.
     * When resuming within a batch the partial frame is counted once, without replaying its raw callback
     * or already consumed items. Bind legacy checkpoints to a directory as well as their position.
     * @param directory single-room recording directory
     * @param checkpoint last committed item or completed frame, or null to start from the beginning
     * @param listener synchronous consumer whose exceptions propagate
     * @return number of frames containing new delivery
     * @throws IOException if the checkpoint does not exist, the recording is inconsistent or reading fails
     */
    public static long readAfter(Path directory, HuyaPosition checkpoint, HuyaListener listener) throws IOException {
        List<Path> files = segments(directory);
        long total = expectedFrames(directory, files.size());
        long count = 0, delivered = 0;
        CatalogCursor catalogs = new CatalogCursor();
        String room = null, session = null;
        for (Path file : files) {
            try (var source = Files.newInputStream(file); var input = JSON.createParser(source)) {
                long line = 1;
                JsonToken token = input.nextToken();
                if (token == null && Files.size(file) > 0) throw new IOException("No records in " + file.getFileName());
                while (token != null) {
                    Parsed parsed;
                    try {
                        if (count == total) throw new IOException("More records than declared in summary");
                        if (input.currentTokenLocation().getLineNr() != line) throw new IOException("Empty recording line");
                        parsed = parse(input, count + 1, file);
                        if (input.currentTokenLocation().getLineNr() != line) throw new IOException("Multiline recording");
                        token = input.nextToken();
                        if (token != null && input.currentTokenLocation().getLineNr() == line)
                            throw new IOException("Trailing content on recording line");
                        if (token == null && input.currentLocation().getLineNr() > line + 1)
                            throw new IOException("Empty line after recording");
                        if (count == 0) { room = parsed.frame.roomId(); session = parsed.frame.sessionId(); }
                        if (!room.equals(parsed.frame.roomId()) || !session.equals(parsed.frame.sessionId()))
                            throw new IOException("Room or session changed during replay");
                    } catch (IOException | RuntimeException e) {
                        throw new IOException("Invalid replay record in " + file.getFileName() + " at line " + line
                                + ": " + e.getMessage(), e);
                    }
                    RawFrame raw = parsed.frame;
                    count++;
                    line++;
                    if (checkpoint != null && !checkpoint.sessionId().equals(session))
                        throw new IOException("Checkpoint belongs to another session");
                    var catalog = catalogs.before(parsed);
                    List<HuyaEvent> events = raw.frameType().equals("ContinuationWebSocketFrame")
                            ? List.of(new HuyaEvent.DecodeError(raw,
                                    "Legacy continuation frame has no final-fragment metadata; raw payload retained"))
                            : Protocol.decode(raw, parsed.payload, catalog);
                    if ("in".equals(raw.direction())) {
                        for (var event : events) {
                            if (event instanceof HuyaEvent.Snapshot snapshot && "getResourceInfo".equals(snapshot.function()))
                                catalogs.observed(snapshot, parsed);
                        }
                    }
                    if (checkpoint != null && count < checkpoint.rawSequence()) continue;
                    if (checkpoint != null && count == checkpoint.rawSequence()) {
                        int index = checkpoint.itemIndex();
                        if (index < 0) continue;
                        if (events.stream().noneMatch(e -> e.itemIndex() == index))
                            throw new IOException("Checkpoint item not found at frame " + count);
                        events = events.stream().filter(e -> e.itemIndex() > index).toList();
                        if (events.isEmpty()) continue;
                    } else {
                        listener.onRawFrame(raw);
                    }
                    for (HuyaEvent event : events) listener.onEvent(event);
                    listener.onFrameComplete(HuyaPosition.afterFrame(raw));
                    delivered++;
                }
            }
        }
        if (total >= 0 && count != total) throw new IOException("Expected " + total + " frames, found " + count);
        if (checkpoint != null && checkpoint.rawSequence() > count) throw new IOException("Checkpoint beyond recording");
        return delivered;
    }
}
