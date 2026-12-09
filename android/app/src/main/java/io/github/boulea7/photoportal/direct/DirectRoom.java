package io.github.boulea7.photoportal.direct;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static io.github.boulea7.photoportal.direct.DirectHttp.Failure;
import static io.github.boulea7.photoportal.direct.DirectHttp.object;

final class DirectRoom {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final int HISTORY_LIMIT = 128;
    final String id = token(12);
    private final String viewerToken = token(32), phoneToken = token(32), code;
    private final String expiresAt;
    private final long expiresNanos;
    private final DirectAssets assets;
    private final DirectAssets.Generator generator;
    private final ThreadPoolExecutor worker;
    private final ArrayDeque<JSONObject> history = new ArrayDeque<>();
    private final LinkedHashMap<String, Operation> operations = new LinkedHashMap<>();
    private long seq, uploadVersion;
    private int listeners;
    private String phase = "empty";
    private double x = 0.5, y = 0.5, progress;
    private DirectPhoto photo;
    private DirectAssets.Scene scene;
    private JSONObject reconstruction = object("status", "idle", "photoId", null);
    private FutureTask<Void> job;
    private volatile long generation;
    private volatile boolean closed;

    DirectRoom(DirectAssets assets, DirectAssets.Generator generator, ThreadPoolExecutor worker, long lifetimeMs) {
        this.assets = assets;
        this.generator = generator;
        this.worker = worker;
        expiresAt = Instant.now().plusMillis(lifetimeMs).toString();
        expiresNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lifetimeMs);
        StringBuilder characters = new StringBuilder(8);
        for (int i = 0; i < 8; i++) characters.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        code = characters.toString();
    }

    static String token(int bytes) {
        byte[] entropy = new byte[bytes];
        RANDOM.nextBytes(entropy);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    }

    boolean alive() {
        return !closed && System.nanoTime() - expiresNanos < 0;
    }

    private void ensureOpen() throws Failure {
        if (!alive()) throw new Failure(404, "session_not_found");
    }

    synchronized JSONObject grant(String origin) throws Failure {
        ensureOpen();
        return object("id", id, "viewerToken", viewerToken, "phoneToken", phoneToken,
                "pairCode", code.substring(0, 4) + "-" + code.substring(4),
                "phoneUrl", origin + "/phone/#s=" + id + "&t=" + phoneToken, "expiresAt", expiresAt, "seq", seq);
    }

    synchronized JSONObject pair(Object input) throws Failure {
        ensureOpen();
        if (!(input instanceof String) || !code.equals(((String) input).toUpperCase(Locale.ROOT).replaceAll("[\\s-]", ""))) {
            throw new Failure(404, "code_not_found");
        }
        return object("id", id, "phoneToken", phoneToken, "expiresAt", expiresAt);
    }

    String role(String authorization) throws Failure {
        ensureOpen();
        if (authorization != null && authorization.length() == 50 && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            byte[] candidate = authorization.substring(7).getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(candidate, viewerToken.getBytes(StandardCharsets.US_ASCII))) return "viewer";
            if (MessageDigest.isEqual(candidate, phoneToken.getBytes(StandardCharsets.US_ASCII))) return "phone";
        }
        throw new Failure(403, "invalid_token");
    }

    private JSONObject state() {
        return object("phase", phase, "photo", photo == null ? null : photo.info, "x", x, "y", y,
                "progress", progress, "reconstruction", reconstruction);
    }

    private JSONObject snapshot() {
        return object("seq", seq, "state", state());
    }

    private void emit(String type) {
        ++seq;
        String photoId = photo == null ? null : photo.id;
        JSONObject event = type.equals("reconstruction")
                ? object("seq", seq, "type", type, "phase", phase, "photoId", photoId, "x", x, "y", y,
                        "progress", progress, "reconstruction", reconstruction)
                : object("seq", seq, "type", type, "phase", phase, "photoId", photoId, "x", x, "y", y, "progress", progress);
        if (history.size() == HISTORY_LIMIT) history.removeFirst();
        history.addLast(event);
        notifyAll();
    }

    synchronized JSONObject poll(long after, long waitMs) throws Failure {
        ensureOpen();
        if (waitMs > 0 && after == seq) {
            // Leave connection slots available for the upload, gesture, and scene reads that wake a poll.
            if (listeners >= 4) throw new Failure(429, "too_many_listeners");
            long end = Math.min(expiresNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs));
            listeners++;
            try {
                long remaining;
                while (alive() && after == seq && (remaining = end - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Failure(503, "server_stopped");
            } finally {
                listeners--;
            }
            ensureOpen();
        }
        JSONArray events = new JSONArray();
        if (after >= 0) {
            for (JSONObject event : history) if (event.optLong("seq") > after) events.put(event);
        }
        return object("seq", seq, "state", state(), "events", events,
                "truncated", after >= 0 && !history.isEmpty() && after < history.getFirst().optLong("seq") - 1);
    }

    synchronized long beginUpload() throws Failure {
        ensureOpen();
        return ++uploadVersion;
    }

    synchronized JSONObject stage(long version, DirectPhoto next) throws Failure {
        ensureOpen();
        if (uploadVersion != version) throw new Failure(409, "superseded_upload");
        clearPhoto();
        photo = next;
        phase = "staged";
        reconstruction = object("status", "idle", "photoId", next.id);
        emit("photo");
        return snapshot();
    }

    private void clearPhoto() {
        generation++;
        if (job != null) {
            job.cancel(true);
            worker.remove(job);
            job = null;
        }
        photo = null;
        scene = null;
        phase = "empty";
        x = y = 0.5;
        progress = 0;
        reconstruction = object("status", "idle", "photoId", null);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        clearPhoto();
        history.clear();
        operations.clear();
        notifyAll();
    }

    private static final class Operation {
        final String signature;
        final long seq;
        Operation(String signature, long seq) { this.signature = signature; this.seq = seq; }
    }

    private static Double coordinate(JSONObject input, String field) throws Failure {
        if (!input.has(field)) return null;
        Object value = input.opt(field);
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (Double.isFinite(number) && number >= 0 && number <= 1) return number;
        }
        throw new Failure(400, "invalid_" + field);
    }

    synchronized JSONObject action(String role, JSONObject input) throws Failure {
        ensureOpen();
        String type = input.optString("type");
        Object photoId = input.opt("photoId"), operationId = input.opt("operationId");
        if (photoId != null && !(photoId instanceof String)) throw new Failure(400, "invalid_photo_id");
        if (operationId != null && (!(operationId instanceof String) || !((String) operationId).matches("[A-Za-z0-9_-]{1,80}"))) {
            throw new Failure(400, "invalid_operation_id");
        }
        Double nextX = coordinate(input, "x"), nextY = coordinate(input, "y"), nextProgress = coordinate(input, "progress");
        String key = role + "/" + operationId;
        String signature = new JSONArray().put(type).put(photoId).put(nextX).put(nextY).put(nextProgress).toString();
        Operation prior = operationId == null ? null : operations.get(key);
        if (prior != null) {
            if (!prior.signature.equals(signature)) throw new Failure(409, "operation_conflict");
            return object("seq", seq, "state", state(), "duplicate", true, "appliedSeq", prior.seq);
        }
        if (photoId != null && (photo == null || !photo.id.equals(photoId))) throw new Failure(409, "stale_photo");
        boolean allowed = switch (type) {
            case "lift" -> phase.equals("staged");
            case "move", "drop", "cancel" -> phase.equals("lifted");
            case "replay" -> phase.equals("placed");
            case "reset" -> true;
            default -> throw new Failure(400, "invalid_action");
        };
        if (!allowed) throw new Failure(409, "invalid_transition");
        // A reset also invalidates unfinished uploads. Replay and cancel retain the same ordered photo and scene.
        switch (type) {
            case "reset" -> { uploadVersion++; clearPhoto(); }
            case "replay", "cancel" -> { phase = "staged"; x = y = 0.5; progress = 0; }
            default -> {
                phase = type.equals("drop") ? "placed" : "lifted";
                if (nextX != null) x = nextX;
                if (nextY != null) y = nextY;
                if (nextProgress != null) progress = nextProgress;
                if (type.equals("drop")) progress = 1;
            }
        }
        emit(type);
        if (operationId != null) {
            operations.put(key, new Operation(signature, seq));
            if (operations.size() > HISTORY_LIMIT) operations.remove(operations.keySet().iterator().next());
        }
        return snapshot();
    }

    synchronized DirectHttp.Reply reconstruct(Object id) throws Failure {
        ensureOpen();
        if (photo == null || !photo.id.equals(id)) throw new Failure(409, "stale_photo");
        if (scene != null) return DirectHttp.Reply.json(200, snapshot());
        if (job != null) return DirectHttp.Reply.json(202, snapshot());
        DirectPhoto selected = photo;
        long revision = generation;
        FutureTask<Void> task = new FutureTask<>(() -> { generate(selected, revision); return null; });
        try { worker.execute(task); }
        catch (RejectedExecutionException stopped) { throw new Failure(503, "worker_busy"); }
        job = task;
        reconstruction = object("status", "processing", "photoId", photo.id);
        emit("reconstruction");
        return DirectHttp.Reply.json(202, snapshot());
    }

    private void generate(DirectPhoto selected, long revision) {
        BooleanSupplier cancelled = () -> !alive() || generation != revision || Thread.currentThread().isInterrupted();
        try {
            if (cancelled.getAsBoolean()) return;
            DirectAssets.Scene result = assets.sample(selected.sha);
            if (result == null && !cancelled.getAsBoolean()) result = generator.generate(selected.bytes, cancelled);
            if (cancelled.getAsBoolean()) return;
            if (result == null) throw new IOException("invalid_scene");
            JSONObject meta = result.verifiedMetadata(selected.sha);
            String engine = meta.optString("engine", meta.optString("generator", ""));
            synchronized (this) {
                if (cancelled.getAsBoolean()) return;
                scene = result;
                reconstruction = result.sample == null
                        ? object("status", "ready", "photoId", selected.id, "source", "generated", "engine", engine)
                        : object("status", "ready", "photoId", selected.id, "source", "sample", "sampleId", result.sample, "engine", engine);
                job = null;
                emit("reconstruction");
            }
        } catch (IOException | RuntimeException failure) {
            synchronized (this) {
                if (cancelled.getAsBoolean()) return;
                String reported = failure.getMessage();
                String reason = "generation_timeout".equals(reported) || "invalid_scene".equals(reported)
                        || "engine_unavailable".equals(reported) ? reported : "generation_failed";
                reconstruction = object("status", "failed", "photoId", selected.id, "error", reason);
                job = null;
                emit("reconstruction");
            }
        }
    }

    synchronized DirectHttp.Reply original(String id) throws Failure {
        ensureOpen();
        if (photo == null || !photo.id.equals(id)) throw new Failure(404, "photo_not_found");
        return new DirectHttp.Reply(200, photo.mime, photo.bytes);
    }

    synchronized DirectHttp.Reply scene(String id, String asset) throws Failure {
        ensureOpen();
        if (photo == null || !photo.id.equals(id) || scene == null) throw new Failure(404, "scene_not_found");
        return switch (asset) {
            case "scene.json" -> new DirectHttp.Reply(200, DirectAssets.JSON_TYPE, scene.json);
            case "scene.splat" -> new DirectHttp.Reply(200, "application/octet-stream", scene.splat);
            default -> throw new Failure(404, "not_found");
        };
    }
}
