package dev.huya.connect.sdk;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.EnumMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static dev.huya.connect.sdk.HuyaStatus.State;
import static dev.huya.connect.sdk.Jce.*;

/**
 * One room, one recording session and ordered callbacks across automatic reconnects.
 * The network starts only on {@link #start()}. Always close the client, including after waiting times out.
 * Client threads are daemon threads. A terminal instance cannot be restarted.
 * @see HuyaListener
 * @see HuyaClientMetrics
 */
public final class HuyaClient implements AutoCloseable {
    private final Builder options;
    private final String sessionId = UUID.randomUUID().toString();
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private final ScheduledThreadPoolExecutor control = new ScheduledThreadPoolExecutor(1, threads("huya-control"));
    private final ThreadPoolExecutor callbacks;
    private final AtomicLong callbackBytes = new AtomicLong();
    private final HuyaClientMetrics.Counters counters = new HuyaClientMetrics.Counters();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Recording recorder;
    private volatile HuyaStatus status;
    private volatile boolean stopped;
    private volatile Throwable terminalError;
    private volatile Connection current;
    private volatile Thread callbackThread;
    private String presenterUid;
    private long sequence;
    private int failures, nextEndpoint;
    private boolean launched;
    private final EnumMap<RoomQueries.Kind, HuyaQueryResult<?>> roomValues = new EnumMap<>(RoomQueries.Kind.class);

    private HuyaClient(Builder builder) throws IOException {
        options = builder.copy(); presenterUid = options.presenterUid;
        status = new HuyaStatus(State.NEW, options.roomId, presenterUid, null, Instant.now(), "created");
        resetRoomInfo(null, "Not queried");
        recorder = options.directory == null ? null : new Recording(options.directory);
        callbacks = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(options.capacity), action -> {
                    Thread thread = threads("huya-callback").newThread(action); callbackThread = thread; return thread;
                }) {
            @Override protected void terminated() {
                if (terminalError != null) report(terminalError);
                invoke(() -> options.listener.onStatus(status));
            }
        };
        control.setRemoveOnCancelPolicy(true);
        callbacks.prestartCoreThread();
    }
    /**
     * Creates a builder for one public room.
     * @param roomId nonzero decimal room number, up to 19 digits
     * @return an independent builder
     * @throws IllegalArgumentException if the room number is malformed
     */
    public static Builder builder(String roomId) { return new Builder(roomId); }
    /**
     * Starts or joins the first registration attempt. Retries transient failures automatically.
     * A caller-side timeout does not cancel retries or close the instance.
     * @return a copy of the initial registration future, completed exceptionally on terminal failure before registration
     */
    public synchronized CompletableFuture<Void> start() {
        if (!launched && !stopped) {
            launched = true; control.execute(this::connect);
            control.scheduleAtFixedRate(this::tick, options.tickMillis, options.tickMillis, TimeUnit.MILLISECONDS);
        }
        return started.copy();
    }
    /** @return the latest immutable lifecycle state, including terminal failures before callbacks drain */
    public HuyaStatus status() { return status; }
    /** @return lifetime counters and current callback pressure, without viewer payloads */
    public synchronized HuyaClientMetrics metrics() {
        return counters.snapshot(callbacks.getQueue().size(), options.capacity, callbackBytes.get(),
                options.callbackByteCapacity, recorder);
    }
    /** @return lifetime payment-code and amount diagnostics for decoded inbound gifts before dispatch */
    public synchronized HuyaGiftPaymentMetrics giftPaymentMetrics() {
        return counters.giftPayments.snapshot();
    }
    /**
     * Reads the current connection snapshot without sending any requests. Values reset on disconnect.
     * @return immutable observations with explicit per-field outcomes
     */
    @SuppressWarnings("unchecked")
    public synchronized HuyaRoomInfo roomInfo() {
        return new HuyaRoomInfo((HuyaQueryResult<Long>) roomValues.get(RoomQueries.Kind.FAN_CLUB),
                (HuyaQueryResult<Long>) roomValues.get(RoomQueries.Kind.GUARDIANS),
                (HuyaQueryResult<Long>) roomValues.get(RoomQueries.Kind.FOLLOWERS),
                (HuyaQueryResult<HuyaRoomInfo.LiveInfo>) roomValues.get(RoomQueries.Kind.LIVE),
                (HuyaQueryResult<HuyaRoomInfo.GiftCatalog>) roomValues.get(RoomQueries.Kind.GIFTS));
    }
    /**
     * Refreshes the total fan club membership. Concurrent callers share the request.
     * @return membership count or an unavailable result, independent of ranking list length
     */
    public CompletableFuture<HuyaQueryResult<Long>> refreshFanClubMembers() { return query(RoomQueries.Kind.FAN_CLUB); }
    /**
     * Refreshes the active guardian total. Later URI 6249 pushes replace the count.
     * @return current count or an unavailable result
     */
    public CompletableFuture<HuyaQueryResult<Long>> refreshGuardianCount() { return query(RoomQueries.Kind.GUARDIANS); }
    /**
     * Queries the public HTTP follower total. Later matching URI 3102 pushes replace the count.
     * @return follower count or an unavailable result
     */
    public CompletableFuture<HuyaQueryResult<Long>> refreshFollowerCount() { return query(RoomQueries.Kind.FOLLOWERS); }
    /**
     * Refreshes live state and replay information. For subsequent live pushes use {@link HuyaListener#onLive}.
     * @return live information or an unavailable result
     */
    public CompletableFuture<HuyaQueryResult<HuyaRoomInfo.LiveInfo>> refreshLiveStatus() { return query(RoomQueries.Kind.LIVE); }
    /**
     * Requests a complete directory. A failed or incremental response cannot replace a previously accepted
     * catalog used by gifts on the same connection.
     * @return the result of this refresh, not historical gift prices
     */
    public CompletableFuture<HuyaQueryResult<HuyaRoomInfo.GiftCatalog>> refreshGiftCatalog() { return query(RoomQueries.Kind.GIFTS); }

    private synchronized void resetRoomInfo(Connection c, String detail) {
        for (RoomQueries.Kind kind : RoomQueries.Kind.values())
            roomValues.put(kind, new HuyaQueryResult<>(presenterUid, c == null ? null : c.id, null, null, null,
                    HuyaQueryResult.Outcome.UNKNOWN, null, detail, null, null));
    }
    @SuppressWarnings("unchecked")
    private synchronized <T> CompletableFuture<HuyaQueryResult<T>> query(RoomQueries.Kind kind) {
        Connection c = current;
        if (stopped || c == null || !c.registered)
            return CompletableFuture.completedFuture(new HuyaQueryResult<>(presenterUid, c == null ? null : c.id,
                    null, Instant.now(), null, HuyaQueryResult.Outcome.UNKNOWN, null,
                    stopped ? "Client closed" : "Core groups not registered", null, null));
        Pending existing = c.pending.get(kind);
        if (existing != null) return (CompletableFuture<HuyaQueryResult<T>>) (CompletableFuture<?>) existing.future.copy();
        return (CompletableFuture<HuyaQueryResult<T>>) (CompletableFuture<?>) beginQuery(c, kind, c.nextRequest++).future.copy();
    }
    private synchronized Pending beginQuery(Connection c, RoomQueries.Kind kind, int requestId) {
        Pending p = new Pending(kind, requestId, sequence); c.pending.put(kind, p);
        try { control.execute(() -> sendQuery(c, p)); }
        catch (RejectedExecutionException e) { finishQuery(c, p, null, "Query scheduling closed", null, null, HuyaQueryResult.Outcome.UNKNOWN); }
        return p;
    }
    private synchronized void sendQuery(Connection c, Pending p) {
        if (stopped || current != c || c.pending.get(p.kind) != p) return;
        try { sendQueryRequest(c, p); }
        catch (RuntimeException e) { finishQuery(c, p, null, "Query request could not be sent", null, null, HuyaQueryResult.Outcome.FAILED); }
    }
    private void sendQueryRequest(Connection c, Pending p) {
        if (p.kind != RoomQueries.Kind.FOLLOWERS) {
            send(c, RoomQueries.request(p.kind, c.guid, presenterUid, options.roomId, p.id));
            return;
        }
        URI uri = URI.create(options.followerEndpoint + "?from_key=0&from_type=1&to_key=" + presenterUid + "&to_type=2");
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(options.queryTimeoutMillis))
                .header("User-Agent", "Mozilla/5.0").GET().build();
        p.http = http.sendAsync(request, ignored -> new LimitedBody());
        p.http.whenComplete((response, error) -> execute(() -> {
            Object value = null; String failure = null, sha = null;
            try {
                if (error != null) throw new IOException("Follower HTTP query failed");
                sha = RoomQueries.sha256(response.body());
                if (response.statusCode() != 200) throw new IOException("Follower HTTP status " + response.statusCode());
                value = RoomQueries.followers(response.body());
            } catch (IOException | RuntimeException e) { failure = e.getMessage(); }
            finishQuery(c, p, value, failure, sha, null,
                    failure == null ? HuyaQueryResult.Outcome.SUCCESS : HuyaQueryResult.Outcome.FAILED);
        }));
    }
    private synchronized void queryResponse(Connection c, HuyaEvent.Snapshot snapshot, String sha) {
        if (stopped || current != c) return;
        Pending pending = null;
        for (Pending p : c.pending.values()) if (Integer.toString(p.id).equals(snapshot.requestId())) { pending = p; break; }
        if (pending == null) return;
        if (elapsed(System.nanoTime(), pending.created) > options.queryTimeoutMillis) {
            finishQuery(c, pending, null, "Query timeout", null, null, HuyaQueryResult.Outcome.FAILED);
            return;
        }
        Object value = null; String failure = null;
        try { value = RoomQueries.parse(pending.kind, snapshot, presenterUid); }
        catch (RuntimeException e) { failure = e.getMessage(); }
        if (value instanceof HuyaRoomInfo.GiftCatalog catalog) {
            c.catalog = new HuyaCatalogMatch.View(catalog, snapshot.raw().receivedAt(), snapshot.raw().sequence(), sha);
            counters.catalog(c.catalog);
        }
        finishQuery(c, pending, value, failure, sha, snapshot,
                failure == null ? HuyaQueryResult.Outcome.SUCCESS : HuyaQueryResult.Outcome.FAILED);
    }
    private synchronized void finishQuery(Connection c, Pending p, Object value, String detail, String sha,
                                          HuyaEvent evidence, HuyaQueryResult.Outcome outcome) {
        if (current != c || c.pending.get(p.kind) != p) return;
        c.pending.remove(p.kind);
        if (p.kind == RoomQueries.Kind.GIFTS && outcome == HuyaQueryResult.Outcome.FAILED) counters.catalogFailures++;
        Instant receivedAt = evidence != null ? evidence.raw().receivedAt() : sha != null ? Instant.now() : null;
        var result = new HuyaQueryResult<>(presenterUid, c.id, Integer.toString(p.id), p.at, receivedAt, outcome,
                value, detail, sha, evidence);
        HuyaQueryResult<?> old = roomValues.get(p.kind);
        // The clock can give a query and the following push the same timestamp.
        if (!(old.evidence() instanceof HuyaEvent.Message push) || push.raw().sequence() <= p.sequenceAtStart)
            roomValues.put(p.kind, result);
        p.future.completeAsync(() -> result);
    }
    private synchronized void timeoutQueries(Connection c) {
        for (Pending p : List.copyOf(c.pending.values())) {
            if (elapsed(System.nanoTime(), p.created) > options.queryTimeoutMillis) {
                finishQuery(c, p, null, "Query timeout", null, null, HuyaQueryResult.Outcome.FAILED);
                if (p.http != null) p.http.cancel(true);
            }
        }
    }
    private synchronized void cancelQueries(Connection c, String detail) {
        if (c == null) return;
        for (Pending p : List.copyOf(c.pending.values())) {
            var result = new HuyaQueryResult<>(presenterUid, c.id, Integer.toString(p.id), p.at, null,
                    HuyaQueryResult.Outcome.UNKNOWN, null, detail, null, null);
            p.future.completeAsync(() -> result);
            if (p.http != null) p.http.cancel(true);
        }
        c.pending.clear();
    }
    private synchronized void roomPush(Connection c, HuyaEvent.Message message, String sha) {
        if (stopped || current != c || !c.registered || message.decodeError() != null) return;
        RoomQueries.Kind kind; Object value;
        try {
            if (message.uri() == 3102 && presenterUid.equals(message.fields().get("pid"))) {
                kind = RoomQueries.Kind.FOLLOWERS; value = message.fields().get("subscribe_count");
            } else if (message.uri() == 6249 && (message.group().isEmpty() || message.group().equals("live:" + presenterUid)
                    || message.group().equals("chat:" + presenterUid) || message.group().equals("comm:vipbar_" + presenterUid))) {
                kind = RoomQueries.Kind.GUARDIANS; value = RoomQueries.count(message.jce(), 0);
            } else return;
        } catch (RuntimeException e) { return; } // Original malformed message/error remains available to the listener.
        roomValues.put(kind, new HuyaQueryResult<>(presenterUid, c.id, null, null, message.raw().receivedAt(),
                HuyaQueryResult.Outcome.SUCCESS, value, "Push update", sha, message));
    }
    private static final class Pending {
        final RoomQueries.Kind kind; final int id; final Instant at = Instant.now(); final long created = System.nanoTime();
        final long sequenceAtStart;
        final CompletableFuture<HuyaQueryResult<Object>> future = new CompletableFuture<>();
        CompletableFuture<HttpResponse<byte[]>> http;
        Pending(RoomQueries.Kind kind, int id, long sequenceAtStart) {
            this.kind = kind; this.id = id; this.sequenceAtStart = sequenceAtStart;
        }
    }

    private void connect() {
        if (stopped) return;
        synchronized (this) { if (failures > 0) counters.attempts++; }
        transition(State.CONNECTING, "opening anonymous connection");
        try {
            if (presenterUid == null) presenterUid = resolve();
            if (stopped) return;
            var connection = new Connection(); current = connection; resetRoomInfo(connection, "New connection; not queried");
            connection.endpointIndex = nextEndpoint;
            URI endpoint = options.endpoints.get(nextEndpoint);
            nextEndpoint = (nextEndpoint + 1) % options.endpoints.size();
            http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
                    .header("Origin", "https://www.huya.com")
                    .buildAsync(Protocol.connectUrl(endpoint, connection.guid), connection)
                    .whenComplete((socket, error) -> {
                        if (error != null) execute(() -> recover(connection, new IOException("WebSocket connection failed", error)));
                        else if (stopped || current != connection) socket.abort();
                    });
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception e) { recover(current, new IOException("Room metadata resolution failed: " + e.getClass().getSimpleName(), e)); }
    }
    private String resolve() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://www.huya.com/" + options.roomId))
                .timeout(Duration.ofSeconds(15)).header("User-Agent", "Mozilla/5.0").GET().build();
        HttpResponse<byte[]> response = http.send(request, ignored -> new LimitedBody());
        if (response.statusCode() != 200) throw new IOException("Room HTTP status " + response.statusCode());
        if (!request.uri().equals(response.uri())) throw new IOException("Room page redirected; supply a verified presenter UID");
        return resolveHtml(options.roomId, new String(response.body(), StandardCharsets.UTF_8));
    }
    private static final ObjectMapper PAGE_JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static JsonNode pageObject(String html, String expression) throws IOException {
        var match = Pattern.compile(expression).matcher(html);
        if (!match.find()) throw new IOException("Public room metadata missing");
        int offset = match.end();
        if (match.find()) throw new IOException("Ambiguous public room metadata");
        // Parse just the assigned object. Further script statements are not part of its JSON.
        JsonNode node = PAGE_JSON.readTree(html.substring(offset));
        if (node == null || !node.isObject()) throw new IOException("Invalid public room metadata");
        return node;
    }
    private static boolean flagged(JsonNode object, String key) {
        JsonNode flag = object.get(key);
        return flag != null && !flag.asText().equals("0") && !BooleanNode.FALSE.equals(flag);
    }
    static String resolveHtml(String roomId, String html) throws IOException {
        // An offline page can carry the requested profileRoom together with somebody else's lp
        // and matching stale player data. Never pin that identity for the client's lifetime.
        JsonNode profile = pageObject(html, "\\bTT_PROFILE_INFO\\s*=\\s*");
        JsonNode room = pageObject(html, "\\bTT_ROOM_DATA\\s*=\\s*");
        if (!BooleanNode.TRUE.equals(room.get("isOn")) || !BooleanNode.FALSE.equals(room.get("isOff"))
                || !BooleanNode.FALSE.equals(room.get("isReplay")) || flagged(room, "recommendStatus")
                || flagged(room, "isRedirectHuya") || "OFF".equals(room.path("state").asText()))
            throw new IOException("Cannot confirm active room; supply a verified presenter UID");
        JsonNode players = pageObject(html, "\\bstream\\s*:\\s*(?=\\{)").path("data");
        if (!players.isArray() || players.size() != 1) throw new IOException("Missing or ambiguous room player");
        JsonNode live = players.get(0).path("gameLiveInfo");
        String uid = profile.path("lp").asText();
        String liveId = room.path("liveId").asText();
        if (!roomId.equals(profile.path("profileRoom").asText()) || !roomId.equals(room.path("profileRoom").asText())
                || !roomId.equals(live.path("profileRoom").asText()) || flagged(live, "recommendStatus")
                || !liveId.matches("[1-9][0-9]{0,19}") || !liveId.equals(live.path("liveId").asText())
                || !uid.matches("[1-9][0-9]{0,18}") || !uid.equals(live.path("uid").asText()))
            throw new IOException("Public room identity mismatch");
        try { Long.parseLong(uid); } catch (NumberFormatException e) { throw new IOException("Presenter UID out of range"); }
        return uid;
    }
    private void tick() {
        try {
            Connection c = current;
            if (stopped || c == null || c.socket == null) return;
            long now = System.nanoTime();
            timeoutQueries(c);
            if (!c.registered && elapsed(now, c.opened) > options.registrationMillis)
                recover(c, new IOException("Core registration timeout"));
            else if (elapsed(now, c.lastResponse) > options.receiveMillis)
                recover(c, new IOException("Protocol receive timeout"));
            else if (elapsed(now, c.lastHeartbeat) >= options.heartbeatMillis) {
                send(c, Protocol.command(20, new byte[0], 0)); c.lastHeartbeat = now;
            }
        } catch (Exception e) { recover(current, new IOException("Heartbeat processing failed", e)); }
    }
    private static long elapsed(long now, long then) { return TimeUnit.NANOSECONDS.toMillis(now - then); }
    private void send(Connection c, byte[] bytes) {
        if (stopped || current != c) return;
        accept(c, "out", "BinaryWebSocketFrame", bytes);
        if (stopped) return;
        c.outgoing = c.outgoing.thenCompose(ignored -> c.socket.sendBinary(ByteBuffer.wrap(bytes), true))
                .thenApply(ignored -> (Void) null);
        c.outgoing.whenComplete((socket, error) -> {
            if (error != null) execute(() -> recover(c, new IOException("WebSocket send failed", error)));
        });
    }
    private synchronized void accept(Connection c, String direction, String type, byte[] bytes) {
        if (stopped || current != c) return;
        var raw = new RawFrame(options.roomId, sessionId, c.id, ++sequence, Instant.now(), direction,
                type, Base64.getEncoder().encodeToString(bytes));
        counters.frame(raw, bytes.length);
        try {
            String hash = recorder == null ? null : recorder.recordRaw(raw, bytes, c.catalog == null ? 0L : c.catalog.sequence());
            List<HuyaEvent> events = Protocol.decode(raw, bytes, c.catalog);
            if ("in".equals(direction)) counters.events(events, raw.receivedAt());
            if (recorder != null) for (HuyaEvent event : events) recorder.recordEvent(event);
            if (direction.equals("in")) {
                for (HuyaEvent event : events) {
                    if (event instanceof HuyaEvent.Command command) {
                        c.lastResponse = System.nanoTime();
                        if (command.opcode() == 21) c.lastHeartbeatReply = c.lastResponse;
                        if (command.opcode() == 17) execute(() -> registration(c, command));
                    }
                    if (event instanceof HuyaEvent.Snapshot snapshot) {
                        String sha = hash != null ? hash : RoomQueries.sha256(bytes);
                        // Pin catalogs in receive order before another frame can be projected.
                        if ("getResourceInfo".equals(snapshot.function())) queryResponse(c, snapshot, sha);
                        else execute(() -> queryResponse(c, snapshot, sha));
                    }
                    if (event instanceof HuyaEvent.Message message && (message.uri() == 3102 || message.uri() == 6249)) {
                        if (hash == null) hash = RoomQueries.sha256(bytes);
                        String sha = hash;
                        execute(() -> roomPush(c, message, sha));
                    }
                }
            }
            dispatch(bytes.length, () -> {
                boolean ok = invoke(() -> options.listener.onRawFrame(raw));
                for (HuyaEvent event : events) ok &= invoke(() -> options.listener.onEvent(event));
                if (!ok) counters.checkpointBlocked = true;
                if (!counters.checkpointBlocked && !invoke(() -> options.listener.onFrameComplete(HuyaPosition.afterFrame(raw))))
                    counters.checkpointBlocked = true;
            });
        } catch (IOException e) {
            counters.recordingFailures++;
            terminate(State.FAILED, new IOException("Recording failed", e));
        }
        catch (RuntimeException e) { terminate(State.FAILED, e); }
    }
    private synchronized void registration(Connection c, HuyaEvent.Command command) {
        if (stopped || current != c) return;
        try {
            List<Field> ack = Jce.decode(bytes(command.jce(), 1));
            long code = number(ack, 0, -1);
            if ("2".equals(command.requestId())) {
                if (code != 0) dispatch(() -> report(new IOException("Auxiliary registration rejected: " + code)));
                return;
            }
            if (!"1".equals(command.requestId()) || c.registered) return;
            if (code != 0) { recover(c, new IOException("Core registration rejected: " + code)); return; }
            c.registered = true;
            counters.endDisconnect();
            transition(State.RUNNING, "core groups registered");
            started.completeAsync(() -> null);
            byte[] user = Protocol.user(c.guid);
            send(c, Protocol.wup("getLiveRoomActivityBanner", concat(user, integer(1, Long.parseLong(presenterUid))), 100));
            beginQuery(c, RoomQueries.Kind.GIFTS, 101);
            for (RoomQueries.Kind kind : RoomQueries.Kind.values())
                if (kind != RoomQueries.Kind.GIFTS) beginQuery(c, kind, c.nextRequest++);
        } catch (RuntimeException e) { recover(c, new IOException("Invalid registration response", e)); }
    }
    private synchronized void recover(Connection c, Throwable error) {
        if (stopped || current != c) return;
        if (c != null && c.registered) counters.disconnected();
        if (c != null && c.registered && elapsed(System.nanoTime(), c.opened) >= 180_000) failures = 0;
        cancelQueries(c, "Connection changed"); current = null; resetRoomInfo(null, "Connection unavailable");
        if (c != null) c.abort();
        failures++;
        dispatch(() -> report(error));
        transition(State.BACKOFF, error.getMessage());
        long delay = Math.min(60_000, options.backoffMillis * (1L << Math.min(failures - 1, 6)));
        if (options.jitter) delay += java.util.concurrent.ThreadLocalRandom.current().nextLong(1000);
        long now = System.nanoTime();
        var diagnostic = new HuyaConnectionDiagnostic(options.roomId, presenterUid, c == null ? null : c.id,
                Instant.now().toString(), c == null ? null : c.endpointIndex, error.getMessage(),
                c == null ? null : c.closeCode, HuyaConnectionDiagnostic.causeTypes(error),
                c == null || c.socket == null ? null : elapsed(now, c.lastResponse),
                c == null || c.lastHeartbeatReply == 0 ? null : elapsed(now, c.lastHeartbeatReply), delay);
        dispatch(() -> invoke(() -> options.listener.onConnectionDiagnostic(diagnostic)));
        if (!stopped) control.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
    }
    private synchronized void transition(State state, String detail) {
        if (stopped) return;
        status = new HuyaStatus(state, options.roomId, presenterUid, current == null ? null : current.id, Instant.now(), detail);
        HuyaStatus snapshot = status;
        dispatch(() -> invoke(() -> options.listener.onStatus(snapshot)));
    }
    private void dispatch(Runnable action) {
        dispatch(0, action);
    }
    private void dispatch(int bytes, Runnable action) {
        if (stopped) return;
        // The only byte producer is synchronized accept(). Retain the charge through the last callback.
        if (bytes > options.callbackByteCapacity - callbackBytes.get()) {
            counters.byteOverflows++;
            terminate(State.FAILED, new IllegalStateException("Callback byte capacity exceeded"));
            return;
        }
        long reserved = callbackBytes.addAndGet(bytes);
        try {
            callbacks.execute(() -> {
                long begin = System.nanoTime();
                try { action.run(); }
                finally {
                    callbackBytes.addAndGet(-bytes);
                    long nanos = System.nanoTime() - begin;
                    counters.totalNanos += nanos;
                    counters.maxNanos = Math.max(counters.maxNanos, nanos);
                    counters.completed++;
                }
            });
            counters.peakBytes = Math.max(counters.peakBytes, reserved);
            counters.peakQueue = Math.max(counters.peakQueue, callbacks.getQueue().size());
        } catch (RejectedExecutionException e) {
            callbackBytes.addAndGet(-bytes);
            if (!stopped) {
                counters.countOverflows++;
                terminate(State.FAILED, new IllegalStateException("Callback buffer overflow"));
            }
        }
    }
    private void execute(Runnable action) {
        if (stopped) return;
        try { control.execute(action); } catch (RejectedExecutionException ignored) { /* closed concurrently */ }
    }
    private boolean invoke(Runnable action) {
        try { action.run(); return true; }
        catch (Throwable e) { counters.callbackFailures.incrementAndGet(); report(e); return false; }
    }
    private void report(Throwable error) {
        try { options.listener.onError(error); } catch (Throwable ignored) { counters.callbackFailures.incrementAndGet(); }
    }
    private synchronized void terminate(State state, Throwable error) {
        if (stopped) return;
        stopped = true; terminalError = error;
        counters.endDisconnect();
        cancelQueries(current, "Client closed");
        resetRoomInfo(null, "Client closed");
        if (current != null) current.abort();
        control.shutdownNow();
        try { if (recorder != null) recorder.close(); }
        catch (IOException e) {
            counters.recordingFailures++; state = State.FAILED;
            if (terminalError == null) terminalError = e; else terminalError.addSuppressed(e);
        }
        status = new HuyaStatus(state, options.roomId, presenterUid, current == null ? null : current.id,
                Instant.now(), terminalError == null ? "closed" : terminalError.getMessage());
        started.completeExceptionally(terminalError == null ? new IllegalStateException("Client closed") : terminalError);
        callbacks.shutdown();
    }
    /**
     * Closes connections and recording once. From outside the callback thread this waits up to five seconds
     * for queued work. Inspect {@link #status()} for recording failures during shutdown.
     */
    @Override public void close() {
        terminate(State.CLOSED, null);
        if (Thread.currentThread() != callbackThread) {
            try { callbacks.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
    private static ThreadFactory threads(String name) {
        return action -> { Thread thread = new Thread(action, name); thread.setDaemon(true); return thread; };
    }

    /** Bounds bytes before aggregation; the request timeout covers the complete body subscriber. */
    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        java.util.concurrent.Flow.Subscription subscription;
        long size;
        boolean failed;
        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
            subscription = value; delegate.onSubscribe(value);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (failed) return;
            for (ByteBuffer buffer : buffers) size += buffer.remaining();
            if (size > 4 * 1024 * 1024) {
                failed = true; subscription.cancel(); delegate.onError(new IOException("Room HTML limit"));
            } else delegate.onNext(buffers);
        }
        @Override public void onError(Throwable error) { if (!failed) { failed = true; delegate.onError(error); } }
        @Override public void onComplete() { if (!failed) delegate.onComplete(); }
    }

    private final class Connection implements WebSocket.Listener {
        final String guid = UUID.randomUUID().toString().replace("-", "");
        final String id = UUID.randomUUID().toString();
        final MessageBuffer buffer = new MessageBuffer(options.maxMessageBytes);
        HuyaCatalogMatch.View catalog;
        volatile WebSocket socket;
        volatile long opened, lastResponse, lastHeartbeat, lastHeartbeatReply;
        int endpointIndex;
        Integer closeCode;
        volatile boolean registered;
        int nextRequest = 1000;
        final EnumMap<RoomQueries.Kind, Pending> pending = new EnumMap<>(RoomQueries.Kind.class);
        CompletableFuture<Void> outgoing = CompletableFuture.completedFuture(null);
        @Override public void onOpen(WebSocket socket) {
            this.socket = socket;
            if (stopped || current != this) { socket.abort(); return; }
            opened = lastResponse = lastHeartbeat = System.nanoTime();
            execute(() -> {
                transition(State.REGISTERING, "waiting for core group ACK");
                send(this, Protocol.groups(List.of("live:" + presenterUid, "chat:" + presenterUid), 1));
                send(this, Protocol.groups(List.of("comm:vipbar_" + presenterUid), 2));
            });
            socket.request(1);
        }
        void abort() {
            buffer.clear();
            catalog = null;
            if (socket != null) socket.abort();
        }
        @Override public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            synchronized (HuyaClient.this) {
                if (stopped || current != this) return null;
                try {
                    byte[] payload = buffer.append(data, last);
                    if (payload != null) accept(this, "in", "BinaryWebSocketFrame", payload);
                } catch (IllegalStateException e) { terminate(State.FAILED, e); }
            }
            if (!stopped) socket.request(1);
            return null;
        }
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            synchronized (HuyaClient.this) {
                if (stopped || current != this) return null;
                try {
                    byte[] payload = buffer.appendText(data, last);
                    if (payload != null) accept(this, "in", "TextWebSocketFrame", payload);
                } catch (IllegalStateException e) { terminate(State.FAILED, e); }
            }
            if (!stopped) socket.request(1);
            return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            execute(() -> { closeCode = code; recover(this, new IOException("WebSocket closed: " + code)); }); return null;
        }
        @Override public void onError(WebSocket socket, Throwable error) {
            execute(() -> recover(this, new IOException("WebSocket receive failed", error)));
        }
    }
    /** Mutable configuration copied by {@link #build()}. Each build creates an independent client. */
    public static final class Builder {
        private final String roomId;
        private String presenterUid;
        private HuyaListener listener = new HuyaListener() { };
        private Path directory;
        private int capacity = 256;
        private int maxMessageBytes = RawFrame.MAX_PAYLOAD_BYTES;
        private long callbackByteCapacity = 128L * 1024 * 1024;
        private List<URI> endpoints = List.of(URI.create("wss://wsapi.huya.com/"), URI.create("wss://cdnws.api.huya.com/"));
        private long heartbeatMillis = 30_000, registrationMillis = 30_000, receiveMillis = 90_000;
        private long tickMillis = 1000, backoffMillis = 2000;
        private boolean jitter = true;
        private long queryTimeoutMillis = 10_000;
        private URI followerEndpoint = URI.create("https://api.huya.com/subscribe/getSubscribeStatus");
        private Builder(String roomId) {
            if (roomId == null || !roomId.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Numeric room ID required");
            this.roomId = roomId;
        }
        /**
         * Pins a verified presenter and skips web page resolution. A room number alone may point to a different presenter.
         * @param uid positive decimal UID in the signed 64-bit range
         * @return this builder
         * @throws IllegalArgumentException if the UID is invalid
         */
        public Builder presenterUid(String uid) {
            if (uid == null || !uid.matches("[1-9][0-9]{0,18}") || Long.parseLong(uid) <= 0)
                throw new IllegalArgumentException("Positive signed-64 presenter UID required");
            presenterUid = uid; return this;
        }
        /**
         * @param listener handler for ordered callbacks on this client
         * @return this builder
         */
        public Builder listener(HuyaListener listener) { this.listener = java.util.Objects.requireNonNull(listener); return this; }
        /**
         * Enables raw and derived NDJSON recording. Recording is disabled by default.
         * @param directory new or empty session directory
         * @return this builder
         */
        public Builder recording(Path directory) { this.directory = java.util.Objects.requireNonNull(directory); return this; }
        /**
         * Bounds pending callback tasks, including status changes. Overflow fails the client.
         * @param capacity positive task count, default 256
         * @return this builder
         * @throws IllegalArgumentException for a nonpositive count
         */
        public Builder callbackCapacity(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException("Positive callback capacity required");
            this.capacity = capacity; return this;
        }
        /**
         * Bounds a complete inbound message, counting all fragments and UTF-8 bytes for text.
         * @param bytes limit from one byte through 64 MiB, default 64 MiB
         * @return this builder
         * @throws IllegalArgumentException outside the supported range
         */
        public Builder maxMessageBytes(int bytes) {
            if (bytes < 1 || bytes > RawFrame.MAX_PAYLOAD_BYTES)
                throw new IllegalArgumentException("Message limit must be between 1 byte and 64 MiB");
            maxMessageBytes = bytes; return this;
        }
        /**
         * Bounds queued and running raw payload bytes across both directions. Derived objects consume additional heap.
         * @param bytes positive budget, default 128 MiB
         * @return this builder
         * @throws IllegalArgumentException for a nonpositive budget
         */
        public Builder callbackByteCapacity(long bytes) {
            if (bytes < 1) throw new IllegalArgumentException("Positive callback byte capacity required");
            callbackByteCapacity = bytes; return this;
        }
        /**
         * Configures room query timeouts independently of registration and heartbeat timeouts.
         * @param timeout at least one millisecond, default ten seconds
         * @return this builder
         * @throws IllegalArgumentException if the duration rounds down to zero or is negative
         */
        public Builder queryTimeout(Duration timeout) {
            long millis = java.util.Objects.requireNonNull(timeout).toMillis();
            if (millis < 1) throw new IllegalArgumentException("Positive query timeout required");
            queryTimeoutMillis = millis; return this;
        }
        Builder followerEndpoint(URI endpoint) { followerEndpoint = endpoint; return this; }
        // Package-private transport/timing overrides keep tests local without opening an arbitrary command API.
        Builder transport(List<URI> endpoints, long heartbeat, long registration, long receive) {
            this.endpoints = List.copyOf(endpoints); heartbeatMillis = heartbeat; registrationMillis = registration;
            receiveMillis = receive; tickMillis = 10; backoffMillis = 20; jitter = false; return this;
        }
        private Builder copy() {
            Builder b = new Builder(roomId); b.presenterUid = presenterUid; b.listener = listener; b.directory = directory;
            b.capacity = capacity; b.endpoints = endpoints; b.heartbeatMillis = heartbeatMillis;
            b.maxMessageBytes = maxMessageBytes; b.callbackByteCapacity = callbackByteCapacity;
            b.registrationMillis = registrationMillis; b.receiveMillis = receiveMillis; b.tickMillis = tickMillis;
            b.backoffMillis = backoffMillis; b.jitter = jitter;
            b.queryTimeoutMillis = queryTimeoutMillis; b.followerEndpoint = followerEndpoint; return b;
        }
        /**
         * Creates an unstarted client and opens any configured recording files.
         * @return an independent client to close after use
         * @throws IOException if the recording directory cannot be created, is not empty or cannot be written
         */
        public HuyaClient build() throws IOException { return new HuyaClient(this); }
    }
}
