package io.github.boulea7.photoportal;

import android.app.Application;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import io.github.boulea7.photoportal.direct.DirectHost;
import io.github.boulea7.photoportal.depth.DeviceDepth;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public final class PortalApp extends Application {
    interface Listener { void changed(); }
    final Handler main = new Handler(Looper.getMainLooper());
    final ExecutorService files = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newCachedThreadPool();
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    private final GestureQueue gestures = new GestureQueue(actions, this::sendGesture);
    private final ExecutorService hostWork = Executors.newSingleThreadExecutor();
    private final Set<Listener> listeners = new LinkedHashSet<>();
    final List<PortalPhoto> catalog = new ArrayList<>();
    private final AtomicLong generations = new AtomicLong(SystemClock.elapsedRealtimeNanos());
    volatile RelayApi.Session session;
    private DirectHost directHost;
    private volatile boolean foreground;
    PortalPhoto photo;
    SceneAudio audio;
    String connectionNote = "在同一 Wi-Fi 中连接手机。", sceneNote = "";
    int phase;
    float x = 0.5f, y = 0.5f, progress;
    boolean connecting, direct, muted;
    boolean useRoomDepth;
    String roomDepthStatus = "";
    static final String ROOM_PERMISSION = "com.picovr.permission.SPATIAL_DATA";
    private long connectionAttempt;
    private volatile String desiredRemoteId;
    private volatile long selectedGeneration;
    long emptyGeneration;
    private long localJob;
    private long nextGesture, awaitingGesture, serverMotionSeq = -1;
    private volatile long refreshMotion;
    private JSONObject serverMotion;
    private String remoteSample, playingScene;
    private SharedPreferences preferences;
    private static final String PAIRING_HINT = "手机浏览器打开下方地址，输入配对码。iPhone 也可在拾景的「附近」中连接。";

    @Override public void onCreate() {
        super.onCreate();
        preferences = getSharedPreferences("portal", MODE_PRIVATE);
        audio = new SceneAudio(this);
        muted = audio.isMuted();
        useRoomDepth = preferences.getBoolean("useRoomDepth", true);
        try (InputStream input = getAssets().open("catalog.json")) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            RelayApi.copy(input, data, 64 * 1024);
            JSONArray photos = new JSONObject(data.toString("UTF-8")).getJSONArray("photos");
            for (int index = 0; index < photos.length(); index++) {
                JSONObject sample = photos.getJSONObject(index);
                String id = RelayApi.id(sample.getString("id"));
                String geometry = "scenes/" + id;
                String[] layers = getAssets().list(geometry);
                if (layers == null || !Arrays.asList(layers).containsAll(Arrays.asList("scene.json", "scene.splat"))) geometry = null;
                catalog.add(new PortalPhoto(id, sample.getString("title"), id + ".jpg", geometry, true,
                        generations.incrementAndGet(), null));
            }
        } catch (Exception e) {
            sceneNote = "内置照片读取失败，可从相册导入照片。";
        }
        if (!catalog.isEmpty()) photo = catalog.get(0);
        String stored = preferences.getString("session", null);
        if (stored != null) {
            try {
                JSONObject data = new JSONObject(stored);
                session = new RelayApi.Session(data.getString("origin"), data);
                connectionNote = "正在恢复中继连接…";
                startPoll(session);
            } catch (Exception error) {
                preferences.edit().remove("session").apply();
            }
        }
    }

    void attach(Listener listener) {
        listeners.add(listener);
        foreground = true;
        audio.setActive(true);
        changed();
    }

    void detach(Listener listener) {
        listeners.remove(listener);
        foreground = !listeners.isEmpty();
        audio.setActive(foreground);
    }

    void changed() {
        selectedGeneration = photo == null ? 0 : photo.generation;
        String music = photo == null ? null : photo.asset ? photo.id : remoteSample;
        if (!java.util.Objects.equals(music, playingScene)) {
            playingScene = music;
            audio.setScene(music);
        }
        for (Listener listener : new ArrayList<>(listeners)) listener.changed();
    }

    void setMuted(boolean value) {
        muted = value;
        audio.setMuted(value);
        changed();
    }

    String lastOrigin() { return preferences.getString("lastOrigin", ""); }

    void useRoomDepth(boolean enabled) {
        useRoomDepth = enabled;
        if (!enabled) roomDepthStatus = "";
        preferences.edit().putBoolean("useRoomDepth", enabled).apply();
        changed();
    }

    void connect(String endpoint, boolean useDirect) {
        if (connecting) return;
        final long attempt = ++connectionAttempt;
        connecting = true;
        connectionNote = useDirect ? "正在打开手机直连…" : "正在连接中继…";
        changed();
        hostWork.execute(() -> {
            DirectHost local = null;
            try {
                if (useDirect) local = DirectHost.start(this);
                String address = useDirect ? local.origin() : RelayApi.origin(endpoint);
                RelayApi.Session created = RelayApi.connect(address);
                DirectHost started = local;
                main.post(() -> {
                    if (attempt != connectionAttempt) {
                        if (started != null) hostWork.execute(started::stop);
                        return;
                    }
                    releaseHost();
                    directHost = started;
                    direct = useDirect;
                    session = created;
                    desiredRemoteId = null;
                    connecting = false;
                    connectionNote = PAIRING_HINT;
                    SharedPreferences.Editor editor = preferences.edit().remove("session");
                    if (!useDirect) {
                        try { editor.putString("session", created.serialize().toString()); } catch (Exception ignored) {}
                        editor.putString("lastOrigin", address);
                    }
                    editor.apply();
                    changed();
                    startPoll(created);
                });
            } catch (Exception failure) {
                if (local != null) local.stop();
                main.post(() -> {
                    if (attempt != connectionAttempt) return;
                    connecting = false;
                    connectionNote = useDirect ? "直连启动失败，请确认头显已连接 Wi-Fi 后重试。" : "未能连接拾景中继，请检查 Wi-Fi、地址和端口。";
                    changed();
                });
            }
        });
    }

    private void releaseHost() {
        DirectHost previous = directHost;
        directHost = null;
        if (previous != null) hostWork.execute(previous::stop);
    }

    void disconnect() {
        connectionAttempt++;
        session = null;
        desiredRemoteId = null;
        connecting = false;
        direct = false;
        releaseHost();
        preferences.edit().remove("session").apply();
        connectionNote = "连接已关闭，可以重新配对。";
        changed();
    }

    void select(PortalPhoto choice) {
        // Selecting even the same sample starts a new independently grabbable scene.
        photo = new PortalPhoto(choice.id, choice.title, choice.image, choice.geometry, choice.asset,
                generations.incrementAndGet(), choice.remoteId);
        remoteSample = null;
        resetMotion();
        sceneNote = "";
        setPhase(0, .5f, .5f, 0);
        changed();
    }

    void importImage(Uri uri) {
        sceneNote = "正在打开照片…";
        changed();
        files.execute(() -> {
            File file = null;
            try {
                file = File.createTempFile("import-", ".image", getCacheDir());
                try (InputStream in = getContentResolver().openInputStream(uri); FileOutputStream out = new FileOutputStream(file)) {
                    if (in == null) throw new IOException("无法读取照片");
                    RelayApi.copy(in, out, 32 * 1024 * 1024);
                }
                PortalPhoto imported = new PortalPhoto("import-" + UUID.randomUUID(), "导入的照片", file.getPath(),
                        null, false, generations.incrementAndGet(), null);
                Bitmap check = imported.decode(this, 64);
                check.recycle();
                prune(getCacheDir(), "import-", 4);
                main.post(() -> {
                    select(imported);
                    if (session == null || direct) reconstructHere();
                });
            } catch (Exception failure) {
                if (file != null) file.delete();
                main.post(() -> { sceneNote = "无法读取这张照片。请选择小于 32 MiB 的图片。"; changed(); });
            }
        });
    }

    void requestReconstruction() {
        PortalPhoto selected = photo;
        RelayApi.Session pair = session;
        if (selected == null) return;
        if (pair == null || direct && selected.remoteId == null) {
            reconstructHere();
            return;
        }
        String remote = selected.remoteId;
        sceneNote = "正在申请空间重建…";
        changed();
        network.execute(() -> {
            try {
                if (remote == null || !remote.equals(desiredRemoteId)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (selected.asset) {
                        // Keep source bytes for the relay's precomputed sample hash.
                        try (InputStream in = selected.open(this, selected.image)) { RelayApi.copy(in, out, RelayApi.PHOTO_LIMIT); }
                    } else {
                        Bitmap bitmap = selected.decode(this, 2048);
                        try { bitmap.compress(Bitmap.CompressFormat.JPEG, 91, out); } finally { bitmap.recycle(); }
                    }
                    RelayApi.upload(pair, out.toByteArray());
                } else {
                    reconstruct(pair, remote);
                }
            } catch (Exception e) {
                main.post(() -> { if (session == pair) { sceneNote = "重建请求未送达，请重试。"; changed(); } });
            }
        });
    }

    private void reconstructHere() {
        PortalPhoto selected = photo;
        if (selected == null || localJob == selected.generation) return;
        localJob = selected.generation;
        sceneNote = "正在头显上生成空间场景…";
        changed();
        files.execute(() -> {
            try {
                java.util.function.BooleanSupplier cancelled = () -> selectedGeneration != selected.generation;
                DeviceDepth.Scene scene;
                if (selected.asset) {
                    ByteArrayOutputStream encoded = new ByteArrayOutputStream();
                    try (InputStream in = selected.open(this, selected.image)) { RelayApi.copy(in, encoded, RelayApi.PHOTO_LIMIT); }
                    scene = DeviceDepth.reconstruct(this, encoded.toByteArray(), cancelled);
                } else {
                    scene = DeviceDepth.reconstruct(this, new File(selected.image), cancelled);
                }
                File root = new File(getCacheDir(), "local-scenes");
                File dir = new File(root, Long.toString(selected.generation));
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法保存空间场景");
                Files.write(new File(dir, "scene.json").toPath(), scene.json);
                Files.write(new File(dir, "scene.splat").toPath(), scene.splat);
                prune(root, "", 4);
                main.post(() -> {
                    if (selectedGeneration != selected.generation) return;
                    photo = selected.withGeometry(dir.getPath());
                    localJob = 0;
                    sceneNote = "头显已生成高斯场景";
                    changed();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (selectedGeneration != selected.generation) return;
                    localJob = 0;
                    sceneNote = "头显重建未完成，可重试或先进入照片预览。";
                    changed();
                });
            }
        });
    }

    private void reconstruct(RelayApi.Session pair, String remote) throws Exception {
        RelayApi.json("POST", pair.path("/reconstruct"), pair.viewerToken, new JSONObject().put("photoId", remote));
    }

    private void startPoll(RelayApi.Session pair) {
        network.execute(() -> {
            long seq = 0;
            String previousId = null, requested = null, loadedGeometry = null;
            File root = new File(getCacheDir(), "received");
            int retryMs = 500;
            boolean reconnecting = false;
            boolean first = true;
            while (session == pair) {
                boolean pollingEvents = true;
                try {
                    if (!foreground) { Thread.sleep(500); continue; }
                    JSONObject reply = RelayApi.json("GET", pair.path("/events?after=" + seq + "&wait=" + (first ? 0 : 12000)), pair.viewerToken, null);
                    pollingEvents = false;
                    first = false;
                    if (session != pair) return;
                    JSONObject state = reply.getJSONObject("state");
                    long replySeq = reply.getLong("seq");
                    JSONObject image = state.optJSONObject("photo");
                    JSONObject job = state.optJSONObject("reconstruction");
                    String status = job == null ? "idle" : job.optString("status", "idle");
                    if (image != null) {
                        String id = RelayApi.id(image.getString("id"));
                        File local = new File(root, pair.id + "_" + id);
                        if (!local.isDirectory() && !local.mkdirs() && !local.isDirectory()) throw new IOException("无法保存照片");
                        if (!id.equals(previousId)) {
                            File file = new File(local, "image");
                            RelayApi.download(pair, "/photo/" + id, file, RelayApi.PHOTO_LIMIT);
                            String title = image.optString("title", "手机照片");
                            PortalPhoto received = new PortalPhoto(id, title, file.getPath(), null, false, generations.incrementAndGet(), id);
                            main.post(() -> {
                                if (session != pair) return;
                                desiredRemoteId = id;
                                remoteSample = null;
                                photo = received;
                                sceneNote = "照片已收到";
                                resetMotion();
                                serverMotion(replySeq, state);
                                changed();
                            });
                            previousId = id;
                            loadedGeometry = null;
                            prune(root, "", 6);
                        }
                        boolean ready = "ready".equals(status) && job != null && id.equals(job.optString("photoId"));
                        boolean newGeometry = ready && !id.equals(loadedGeometry);
                        if (newGeometry) {
                            String path = "/scene/" + id + "/";
                            RelayApi.download(pair, path + "scene.json", new File(local, "scene.json"), 256 * 1024);
                            RelayApi.download(pair, path + "scene.splat", new File(local, "scene.splat"), RelayApi.SPLAT_LIMIT);
                            loadedGeometry = id;
                        }
                        if (replySeq != seq || reconnecting || newGeometry || refreshMotion != 0) {
                            String note = switch (status) {
                                case "processing" -> "正在生成空间场景…";
                                case "failed" -> "重建未完成，可查看照片预览或重试。";
                                case "ready" -> "高斯场景已就绪";
                                default -> "照片已收到";
                            };
                            main.post(() -> {
                                if (session != pair) return;
                                connectionNote = "手机可以继续投送下一张。";
                                if (photo != null && id.equals(photo.remoteId)) {
                                    if (ready) photo = photo.withGeometry(local.getPath());
                                    if (ready) remoteSample = job.optString("sampleId", null);
                                    sceneNote = note;
                                    serverMotion(replySeq, state);
                                }
                                changed();
                            });
                        }
                        if (status.equals("idle") && !id.equals(requested)) {
                            reconstruct(pair, id);
                            requested = id;
                        }
                    } else if (previousId != null) {
                        previousId = null;
                        requested = null;
                        loadedGeometry = null;
                        main.post(() -> {
                            if (session != pair) return;
                            desiredRemoteId = null;
                            remoteSample = null;
                            if (photo != null && photo.remoteId != null) {
                                photo = null;
                                emptyGeneration = generations.incrementAndGet();
                                sceneNote = "等待手机投送下一张照片。";
                                resetMotion();
                                setPhase(0, .5f, .5f, 0);
                            }
                            changed();
                        });
                    } else if (reconnecting || seq == 0) {
                        main.post(() -> { if (session == pair) { connectionNote = PAIRING_HINT; changed(); } });
                    }
                    seq = replySeq;
                    reconnecting = false;
                    retryMs = 500;
                } catch (Exception failure) {
                    if (session != pair) return;
                    // A download can return 404 when a new upload replaces it mid-flight.
                    boolean expired = failure instanceof RelayApi.StatusException s && (s.status == 401 || s.status == 403
                            || pollingEvents && (s.status == 410 || s.status == 404));
                    if (expired) {
                        main.post(() -> {
                            if (session != pair) return;
                            disconnect();
                            connectionNote = "配对已过期，请重新连接。";
                            changed();
                        });
                        return;
                    }
                    if (!reconnecting) main.post(() -> {
                        if (session == pair) { connectionNote = "连接中断，正在重试…"; changed(); }
                    });
                    reconnecting = true;
                    SystemClock.sleep(retryMs);
                    retryMs = Math.min(8000, retryMs * 2);
                }
            }
        });
    }

    // All phase reads and writes used by activities are confined to the main looper.
    private void setPhase(int newPhase, float px, float py, float amount) {
        if (newPhase != phase && newPhase > 0) audio.cue(newPhase == 1 ? "grab" : "release", px * 2 - 1);
        phase = newPhase; x = px; y = py; progress = amount;
    }

    private void resetMotion() {
        awaitingGesture = 0;
        refreshMotion = 0;
        serverMotionSeq = -1;
        serverMotion = null;
    }

    private void serverMotion(long seq, JSONObject state) {
        JSONObject remote = state.optJSONObject("photo");
        if (photo == null || remote == null || !remote.optString("id").equals(photo.remoteId)) return;
        if (seq >= serverMotionSeq) { serverMotionSeq = seq; serverMotion = state; }
        // A long poll can deliver an earlier lift after the user's hand has already released.
        if (awaitingGesture != 0 || serverMotion == null) return;
        String name = serverMotion.optString("phase", "staged");
        int stage = name.equals("placed") ? 2 : name.equals("lifted") ? 1 : 0;
        setPhase(stage, unit(serverMotion.optDouble("x", .5)), unit(serverMotion.optDouble("y", .5)),
                stage == 2 ? 1 : unit(serverMotion.optDouble("progress")));
        refreshMotion = 0;
    }

    void localGesture(long generation, String action, float px, float py, float amount) {
        PortalPhoto selected = photo;
        if (selected == null || selected.generation != generation) return;
        boolean regrab = phase == 2 && "lift".equals(action);
        int stage;
        switch (action) {
            case "lift", "move" -> stage = 1;
            case "drop", "place" -> { action = "drop"; stage = 2; }
            case "cancel", "reset", "replay" -> stage = 0;
            default -> { return; }
        }
        setPhase(stage, unit(px), unit(py), stage == 2 ? 1 : unit(amount));
        changed();
        RelayApi.Session pair = session;
        if (pair == null || selected.remoteId == null || !selected.remoteId.equals(desiredRemoteId)) return;
        awaitingGesture = ++nextGesture;
        gestures.offer(new GestureQueue.Event(pair, generation, awaitingGesture, selected.remoteId, action, x, y, progress), regrab);
    }

    private void sendGesture(GestureQueue.Event step) {
        JSONObject response = null;
        for (int attempt = 0; attempt < 2 && session == step.session && selectedGeneration == step.generation; attempt++) {
            try {
                JSONObject payload = new JSONObject().put("type", step.action).put("photoId", step.photoId)
                        .put("x", step.x).put("y", step.y).put("progress", step.progress).put("operationId", step.key);
                response = RelayApi.json("POST", step.session.path("/actions"), step.session.viewerToken, payload);
                break;
            } catch (RelayApi.StatusException rejected) {
                if (rejected.status == 409) {
                    try { response = RelayApi.json("GET", step.session.path("/events?wait=0"), step.session.viewerToken, null); }
                    catch (Exception ignored) {}
                }
                break;
            } catch (Exception transportError) { SystemClock.sleep(180); }
        }
        JSONObject received = response;
        main.post(() -> {
            if (session != step.session || selectedGeneration != step.generation) return;
            if (awaitingGesture == step.serial) awaitingGesture = 0;
            if (received != null && received.optJSONObject("state") != null) {
                serverMotion(received.optLong("seq", -1), received.optJSONObject("state"));
                changed();
            } else if (awaitingGesture == 0) refreshMotion = step.generation;
        });
    }

    private static float unit(double value) { return Double.isFinite(value) ? (float) Math.max(0, Math.min(1, value)) : 0f; }

    private static void prune(File directory, String prefix, int keep) {
        File[] entries = directory.listFiles(f -> f.getName().startsWith(prefix));
        if (entries == null || entries.length <= keep) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = keep; i < entries.length; i++) {
            File entry = entries[i];
            try {
                if (entry.isDirectory()) {
                    File[] parts = entry.listFiles();
                    if (parts != null) for (File part : parts) Files.deleteIfExists(part.toPath());
                }
                Files.deleteIfExists(entry.toPath());
            } catch (IOException ignored) {}
        }
    }
}
