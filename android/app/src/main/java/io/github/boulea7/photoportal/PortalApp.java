package io.github.boulea7.photoportal;

import android.app.Application;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import io.github.boulea7.photoportal.direct.DirectHost;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class PortalApp extends Application {
    interface Listener { void changed(); }
    final Handler main = new Handler(Looper.getMainLooper());
    final ExecutorService files = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newCachedThreadPool();
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    private final GestureQueue gestures = new GestureQueue(actions, this::sendGesture);
    private final HeldPhonePhoto handSelection = new HeldPhonePhoto();
    private final JSONArray sampleHashes = new JSONArray();
    private final Map<String, String> sampleIds = new HashMap<>();
    private final ExecutorService hostWork = Executors.newSingleThreadExecutor();
    private final Set<Listener> listeners = new LinkedHashSet<>();
    final List<PortalPhoto> catalog = new ArrayList<>();
    private final AtomicLong generations = new AtomicLong(SystemClock.elapsedRealtimeNanos());
    volatile RelayApi.Session session;
    private DirectHost directHost;
    private NearbyPhones nearby;
    private RelayDiscovery browserRelays;
    private BrowserPhoneDirectory browserPhones;
    private DirectHost.LanLink attemptedLink;
    private NearbyPhones.Phone invitedPhone, connectedPeer;
    private NearbyPhones.Request invitation;
    private RelayApi.Session invitedRoom;
    private volatile ActivePhone phoneSource;
    private boolean retainedPhonePhoto;
    private Runnable invitationDeadline;
    private boolean autoDirect = true, openingDirect;
    boolean phonePending;
    boolean spatialWindowReady;
    String connectedPhone;
    private volatile boolean foreground;
    PortalPhoto photo;
    SceneAudio audio;
    private static final String NEARBY_HINT = "打开手机上的拾景，在这里选择手机。";
    String connectionNote = NEARBY_HINT, sceneNote = "";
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
    private long localJob, windowRequest;
    private volatile OpticalCapture optical;
    private volatile File heldPhotoDirectory;
    private PortalPhoto heldWithoutScene;
    private long nextGesture, awaitingGesture, serverMotionSeq = -1;
    private volatile long refreshMotion;
    private JSONObject serverMotion;
    private String remoteSample, playingScene;
    private SharedPreferences preferences;
    private static final String PAIRING_HINT = "手机浏览器打开配对地址，输入配对码。";

    private static final class ActivePhone {
        final NearbyPhonePull pull;
        volatile HeldPhonePhoto.Frame latest;
        ActivePhone(NearbyPhonePull pull) { this.pull = pull; }
    }

    static final class OpticalCapture {
        final long id;
        PortalPhoto photo;
        String note = "请对准眼前的照片，按提示捏合确认。";
        int phase, request;
        float x = .5f, y = .5f, progress;
        boolean saving;
        OpticalCapture(long id) { this.id = id; }
    }

    @Override public void onCreate() {
        super.onCreate();
        LibraryXrWindow.install(this);
        preferences = getSharedPreferences("portal", MODE_PRIVATE);
        // A killed XR activity may have left its temporary crop behind.
        files.execute(() -> prune(new File(getCacheDir(), "optical-captures"), "", 0));
        files.execute(() -> prune(new File(getCacheDir(), "window-crops"), "", 0));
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
                String checksum = sample.optString("sha256");
                // Legacy native receivers share the 4 KiB JSON request limit with manual pairing.
                if (sampleHashes.length() < 32 && checksum.matches("[0-9a-f]{64}")) {
                    sampleHashes.put(new JSONObject().put("sha256", checksum));
                }
                if (checksum.matches("[0-9a-f]{64}")) sampleIds.put(checksum, id);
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
        if (PhoneSenderActivity.isPicoHeadset(this)) spatialWindowReady = PhotoLibraryWindow.register(this);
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
        String music = optical != null || photo == null ? null : photo.asset ? photo.id : remoteSample;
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

    void startPhoneDiscovery() { startPhoneDiscovery(browserRelays); }

    void startPhoneDiscovery(RelayDiscovery relays) {
        browserRelays = relays;
        if (browserPhones == null) {
            int boot = -1;
            try { boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1); }
            catch (SecurityException restricted) { }
            browserPhones = new BrowserPhoneDirectory(main, network, preferences, this::browserPhonesChanged, boot);
        }
        if (nearby == null) nearby = new NearbyPhones(this, this::nearbyChanged);
        nearby.start();
        browserPhones.configure(relays, nearby.link());
    }

    void stopPhoneDiscovery() {
        if (nearby != null) nearby.stop();
        if (browserPhones != null) browserPhones.configure(null, null);
        browserRelays = null;
        cancelPhoneRequest();
    }

    List<NearbyPhones.Phone> nearbyPhones() {
        List<NearbyPhones.Phone> phones = browserPhones == null ? new ArrayList<>() : browserPhones.phones();
        if (nearby != null) {
            for (NearbyPhones.Phone phone : nearby.phones()) {
                if (phones.stream().noneMatch(phone::sameEndpoint)) phones.add(phone);
            }
        }
        phones.sort(Comparator.comparing((NearbyPhones.Phone phone) -> phone.name).thenComparing(phone -> phone.key));
        return phones;
    }

    private boolean currentPhone(NearbyPhones.Phone phone) {
        if (phone == null) return false;
        return phone.route.isEmpty() ? nearby != null && nearby.current(phone) : browserPhones != null && browserPhones.current(phone);
    }

    Set<String> browserPages() {
        return browserPhones == null ? Collections.emptySet() : browserPhones.pages();
    }

    String savedBrowserRelay() { return preferences.getString(BrowserPhoneDirectory.SAVED, ""); }

    void saveBrowserRelay(String input, Consumer<String> done) {
        if (browserPhones != null) browserPhones.save(input, done);
        else done.accept("请先连接与电脑相同的 Wi-Fi。");
    }

    void forgetBrowserRelay() {
        if (browserPhones != null) browserPhones.forget();
        else preferences.edit().remove(BrowserPhoneDirectory.SAVED).remove(BrowserPhoneDirectory.VERIFIED_PEER).apply();
    }

    private void browserPhonesChanged() {
        if (invitedPhone != null && !invitedPhone.route.isEmpty() && !currentPhone(invitedPhone)) {
            invitationFailed("这台网页手机已离开，请重新选择。");
        } else {
            changed();
        }
    }

    boolean isConnectedPhone(NearbyPhones.Phone phone) {
        if (!direct || session == null || phone == null || connectedPeer == null) return false;
        if (phone.sameAdvertisement(connectedPeer)) return true;
        // Browsing restarts after returning from MR. Only mark the opaque route of the still-open grant.
        return phoneSource != null && !phone.route.isEmpty() && phone.sameDirectoryRow(connectedPeer)
                && nearby != null && directHost != null && NearbyPhones.sameLink(nearby.link(), directHost.link());
    }

    String pendingPhoneName() { return invitedPhone == null ? null : invitedPhone.name; }

    void cancelPhoneRequest() {
        if (!phonePending) return;
        cancelInvitation();
        connectionNote = connectedPhone == null ? "已取消连接请求。" : "已取消请求，仍连接「" + connectedPhone + "」。";
        changed();
    }

    private void nearbyChanged() {
        if (!nearby.active()) return;
        DirectHost.LanLink link = nearby.link();
        if (browserRelays != null && link != null) browserRelays.start(link.network);
        if (browserPhones != null) browserPhones.configure(browserRelays, link);
        if (directHost != null && !NearbyPhones.sameLink(directHost.link(), link)) {
            cancelInvitation();
            if (phoneSource != null && phoneSource.latest != null) {
                retainReceivedPhone(phoneSource, false, "Wi-Fi 已改变，已收到的照片仍可拿取。");
            } else {
                closeConnection(false);
                connectionNote = "局域网已改变，请重新选择手机。";
            }
        }
        if (link == null) {
            attemptedLink = null;
            if (session == null && !connecting && !retainedPhonePhoto) connectionNote = "请将头显和手机连接到同一 Wi-Fi。";
        } else if (session == null && !connecting && autoDirect && !NearbyPhones.sameLink(attemptedLink, link)) {
            attemptedLink = link;
            connect("", true);
        }
        changed();
    }

    void connectPhone(NearbyPhones.Phone phone) {
        if (phone == null || phonePending || connecting && !openingDirect) return;
        if (!currentPhone(phone)) {
            connectionNote = "这台手机已离开，请从附近列表重新选择。";
            changed();
            return;
        }
        if (isConnectedPhone(phone)) {
            connectionNote = "已连接「" + phone.name + "」，可在手机上继续选图。";
            changed();
            return;
        }
        invitedPhone = phone;
        phonePending = true;
        autoDirect = true;
        if (directHost != null) invite();
        else if (!connecting) connect("", true);
    }

    private void invite() {
        NearbyPhones.Phone phone = invitedPhone;
        DirectHost host = directHost;
        if (!currentPhone(phone) || !NearbyPhones.sameLink(nearby.link(), host.link())) {
            invitationFailed("这台手机已离开，请重新选择。");
            return;
        }
        RelayApi.Session room;
        try { room = new RelayApi.Session(host.origin(), host.invitePhone()); }
        catch (Exception unavailable) { invitationFailed("无法建立直连，请重试。"); return; }
        invitedRoom = room;
        NearbyPhones.Request request = new NearbyPhones.Request();
        invitation = request;
        String name = null;
        try { name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME); }
        catch (SecurityException restricted) { }
        String headsetName = NearbyPhones.displayName(name, NearbyPhones.displayName(Build.MODEL, "PICO"));
        connectionNote = "等待「" + phone.name + "」在手机上同意…";
        changed();
        // Bound the whole consent exchange, including a delayed or incomplete HTTP response.
        invitationDeadline = () -> { if (invitation == request) invitationFailed("手机确认超时，请重新选择。"); };
        main.postDelayed(invitationDeadline, 55_000);
        network.execute(() -> {
            try {
                NearbyPhonePull pull = request.invite(host.link(), phone, room, headsetName, sampleHashes);
                main.post(() -> {
                    if (invitation != request) return;
                    if (!host.finishInvitation(room.id, true)) {
                        invitationFailed("连接请求已过期，请重试。");
                        return;
                    }
                    clearInvitation();
                    stopPhonePull(true);
                    session = room;
                    connectedPeer = phone;
                    connectedPhone = phone.name;
                    clearPhonePhoto(true);
                    connectionNote = "已连接「" + phone.name + "」，等待手机选图。";
                    changed();
                    startPoll(room);
                    if (pull != null) startPhonePull(host, room, pull);
                });
            } catch (Exception error) {
                String note = error instanceof RelayApi.StatusException http ? switch (http.status) {
                    case 403 -> "手机拒绝了连接请求。";
                    case 409 -> "手机正处理其他请求，请稍后再试。";
                    case 408 -> "手机确认超时，请重新选择。";
                    default -> "手机未能确认连接，请重试。";
                } : error instanceof SocketTimeoutException ? "手机确认超时，请重新选择。" : "未能连接这台手机，请确认拾景在前台。";
                main.post(() -> { if (invitation == request) invitationFailed(note); });
            }
        });
    }

    private void clearInvitation() {
        if (invitationDeadline != null) main.removeCallbacks(invitationDeadline);
        invitationDeadline = null;
        invitation = null;
        invitedRoom = null;
        invitedPhone = null;
        phonePending = false;
    }

    private void cancelInvitation() {
        if (directHost != null && invitedRoom != null) directHost.finishInvitation(invitedRoom.id, false);
        NearbyPhones.Request previous = invitation;
        clearInvitation();
        if (previous != null) previous.cancel(network);
        if (retainedPhonePhoto && directHost != null && session == null) { direct = false; releaseHost(); }
    }

    private void startPhonePull(DirectHost host, RelayApi.Session room, NearbyPhonePull pull) {
        ActivePhone source = new ActivePhone(pull);
        phoneSource = source;
        network.execute(() -> {
            int failures = 0;
            while (phoneSource == source && session == room) {
                if (!foreground) { SystemClock.sleep(350); continue; }
                try {
                    boolean acknowledged = pull.step((mime, bytes) -> {
                        if (phoneSource != source || session != room) throw new IOException("共享已结束");
                        JSONObject receipt = host.stagePhonePhoto(room.id, mime, bytes);
                        HeldPhonePhoto.Frame frame = StoredPhonePhoto.save(new File(getCacheDir(), "received"), room.id,
                                receipt, bytes, generations.incrementAndGet());
                        frame.sample = sampleIds.get(frame.state.getJSONObject("photo").optString("sha256"));
                        source.latest = frame;
                        return receipt;
                    });
                    if (acknowledged && pull.singlePhoto) {
                        main.post(() -> retainReceivedPhone(source, true, "照片已收到，可以返回手机相册或直接拿取。"));
                        return;
                    }
                    if (failures > 0) main.post(() -> {
                        if (phoneSource == source && !phonePending) { connectionNote = "手机已恢复连接。"; changed(); }
                    });
                    failures = 0;
                    SystemClock.sleep(950);
                } catch (Exception failure) {
                    if (phoneSource != source || session != room) return;
                    boolean revoked = failure instanceof RelayApi.StatusException http
                            && (http.status == 401 || http.status == 403 || http.status == 410);
                    if (revoked || ++failures >= 4) {
                        main.post(() -> {
                            if (phoneSource != source || session != room) return;
                            if (source.latest != null) {
                                retainReceivedPhone(source, !revoked, "手机已停止共享，已收到的照片仍可拿取。");
                                return;
                            }
                            if (phonePending) {
                                // Ending the old sender must not revoke the separate room awaiting the next phone's consent.
                                stopPhonePull(false);
                                connectedPhone = null;
                                connectedPeer = null;
                                changed();
                                return;
                            }
                            autoDirect = false;
                            closeConnection(false);
                            connectionNote = revoked ? "手机已结束共享，请重新选择手机。" : "手机连接已中断，请打开手机上的拾景并重新连接。";
                            changed();
                        });
                        return;
                    }
                    if (failures == 1) main.post(() -> {
                        if (phoneSource == source && !phonePending) { connectionNote = "手机暂时不可达，正在重新连接…"; changed(); }
                    });
                    SystemClock.sleep(700L << (failures - 1));
                }
            }
        });
    }

    private void stopPhonePull(boolean notifyPhone) {
        ActivePhone previous = phoneSource;
        phoneSource = null;
        if (previous != null) previous.pull.close(network, notifyPhone);
    }

    private void retainReceivedPhone(ActivePhone source, boolean notifyPhone, String note) {
        if (phoneSource != source || source.latest == null) return;
        HeldPhonePhoto.Frame saved = source.latest;
        RelayApi.Session old = session;
        stopPhonePull(notifyPhone);
        session = null;
        connectedPeer = null;
        connectedPhone = null;
        desiredRemoteId = null;
        retainedPhonePhoto = true;
        autoDirect = false;
        resetMotion();
        // A second invitation has its own isolated room. Retire only the old grants while it awaits consent.
        if (phonePending && directHost != null && old != null) directHost.retireRoom(old.id);
        else { direct = false; releaseHost(); }
        if (!phonePending) connectionNote = note;
        String id = saved.photo.remoteId;
        if (photo != null && id.equals(photo.remoteId)) {
            if (remoteSample == null) remoteSample = saved.sample;
        } else if ((photo == null || photo.remoteId != null) && handSelection.pending(id) == null) {
            if (!handSelection.defer(saved)) { showPhoneFrame(saved); return; }
        }
        changed();
        if (photo != null && photo.remoteId != null && photo.geometry == null) reconstructHere();
    }

    private void invitationFailed(String note) {
        cancelInvitation();
        connectionNote = note;
        changed();
    }

    void connect(String endpoint, boolean useDirect) {
        if (connecting) return;
        if (!useDirect) cancelInvitation();
        final long attempt = ++connectionAttempt;
        connecting = true;
        openingDirect = useDirect;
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
                    stopPhonePull(true);
                    directHost = started;
                    direct = useDirect;
                    session = created;
                    if (!retainedPhonePhoto || !useDirect) clearPhonePhoto(false);
                    connectedPeer = null;
                    connectedPhone = null;
                    connecting = false;
                    openingDirect = false;
                    connectionNote = useDirect ? NEARBY_HINT : PAIRING_HINT;
                    SharedPreferences.Editor editor = preferences.edit().remove("session");
                    if (!useDirect) {
                        try { editor.putString("session", created.serialize().toString()); } catch (Exception ignored) {}
                        editor.putString("lastOrigin", address);
                    }
                    editor.apply();
                    changed();
                    startPoll(created);
                    if (invitedPhone != null) invite();
                    else if (nearby != null && nearby.active()) nearbyChanged();
                });
            } catch (Exception failure) {
                if (local != null) local.stop();
                main.post(() -> {
                    if (attempt != connectionAttempt) return;
                    connecting = false;
                    openingDirect = false;
                    cancelInvitation();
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
        autoDirect = false;
        closeConnection(true);
        connectionNote = "连接已关闭，可以重新配对。";
        changed();
    }

    void finishHeadsetSession() {
        windowRequest++;
        if (direct || connecting || retainedPhonePhoto || photo != null && photo.windowCrop) disconnect();
    }

    private void closeConnection(boolean notifyPhone) {
        cancelInvitation();
        stopPhonePull(notifyPhone);
        connectionAttempt++;
        session = null;
        connecting = false;
        openingDirect = false;
        direct = false;
        connectedPeer = null;
        connectedPhone = null;
        clearPhonePhoto(false);
        releaseHost();
        preferences.edit().remove("session").apply();
    }

    private void clearPhonePhoto(boolean waitForPhone) {
        retainedPhonePhoto = false;
        desiredRemoteId = null;
        handSelection.release();
        heldPhotoDirectory = null;
        heldWithoutScene = null;
        if (waitForPhone || photo != null && (photo.remoteId != null || photo.windowCrop)) {
            if (photo != null && photo.windowCrop) discardWindowCrop(photo);
            photo = null;
            remoteSample = null;
            emptyGeneration = generations.incrementAndGet();
            sceneNote = waitForPhone ? "等待手机选择照片。" : "";
            resetMotion();
            setPhase(0, .5f, .5f, 0);
        }
    }

    void select(PortalPhoto choice) {
        if (photo != null && photo.windowCrop && !photo.image.equals(choice.image)) discardWindowCrop(photo);
        retainedPhonePhoto = false;
        // Selecting even the same sample starts a new independently grabbable scene.
        handSelection.release();
        heldWithoutScene = null;
        photo = new PortalPhoto(choice.id, choice.title, choice.image, choice.geometry, choice.asset,
                generations.incrementAndGet(), choice.remoteId, choice.windowCrop);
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

    void importLocalSendPhoto(String mime, byte[] image, Consumer<String> completion) {
        if (connecting) {
            completion.accept("头显正在建立连接，请稍后重试。");
            return;
        }
        cancelInvitation();
        long attempt = ++connectionAttempt;
        DirectHost current = directHost;
        connecting = true;
        changed();
        hostWork.execute(() -> {
            DirectHost local = current;
            try {
                if (local == null) local = DirectHost.start(this);
                DirectHost receiver = local;
                // The confirmed one-time import gets its own room, even when a different phone or relay is active.
                RelayApi.Session imported = new RelayApi.Session(receiver.origin(), receiver.prepareImport(mime, image));
                main.post(() -> {
                    if (attempt != connectionAttempt || !receiver.finishInvitation(imported.id, true)) {
                        receiver.finishInvitation(imported.id, false);
                        if (receiver != current) hostWork.execute(receiver::stop);
                        if (attempt == connectionAttempt) { connecting = false; changed(); }
                        completion.accept("本次接收已结束。");
                        return;
                    }
                    stopPhonePull(true);
                    directHost = receiver;
                    direct = true;
                    session = imported;
                    connectedPeer = null;
                    connectedPhone = null;
                    desiredRemoteId = null;
                    connecting = false;
                    connectionNote = "已接收 LocalSend 照片。";
                    preferences.edit().remove("session").apply();
                    changed();
                    startPoll(imported);
                    completion.accept(null);
                });
            } catch (Exception invalid) {
                if (local != null && local != current) local.stop();
                main.post(() -> {
                    if (attempt == connectionAttempt) { connecting = false; changed(); }
                    completion.accept("照片未能导入，请发送 12 MiB 以内的 JPEG、PNG 或 WebP 图片。");
                });
            }
        });
    }

    void importWindowCrop(byte[] jpeg, Consumer<String> completion) {
        long request = ++windowRequest;
        long generation = generations.incrementAndGet();
        long selection = selectedGeneration, connection = connectionAttempt;
        File root = new File(getCacheDir(), "window-crops");
        File directory = new File(root, Long.toString(generation));
        files.execute(() -> {
            try {
                PortalPhoto crop = LocalPhotoScene.saveCrop(this, directory, jpeg, generation, true);
                main.post(() -> {
                    if (request != windowRequest || selection != selectedGeneration || connection != connectionAttempt) {
                        discardWindowCrop(crop);
                        completion.accept("已切换场景，请重新确认窗口中的照片。");
                        return;
                    }
                    autoDirect = false;
                    closeConnection(true);
                    connectionNote = "已采用共享窗口中的照片。";
                    select(crop);
                    reconstructHere();
                    files.execute(() -> prune(root, "", 4));
                    completion.accept(null);
                });
            } catch (IOException | RuntimeException invalid) {
                main.post(() -> completion.accept("未能读取确认的窗口区域，请重新选择照片。"));
            }
        });
    }

    private void discardWindowCrop(PortalPhoto crop) {
        File source = new File(crop.image).getParentFile();
        File geometry = new File(new File(getCacheDir(), "local-scenes"), Long.toString(crop.generation));
        files.execute(() -> {
            for (File directory : new File[]{source, geometry}) {
                prune(directory, "", 0);
                try { Files.deleteIfExists(directory.toPath()); } catch (IOException ignored) { }
            }
        });
    }

    long beginOpticalCapture() {
        if (optical != null) endOpticalCapture(optical.id);
        optical = new OpticalCapture(generations.incrementAndGet());
        changed();
        return optical.id;
    }

    OpticalCapture opticalCapture(long attempt) {
        OpticalCapture current = optical;
        return current != null && current.id == attempt ? current : null;
    }

    private File opticalDirectory(OpticalCapture capture) {
        return new File(new File(getCacheDir(), "optical-captures"), Long.toString(capture.id));
    }

    void failOpticalCapture(long attempt, String reason) {
        OpticalCapture view = opticalCapture(attempt);
        if (view == null || view.photo != null) return;
        view.request++;
        view.saving = false;
        view.note = reason == null || reason.trim().isEmpty() ? "未取得手机照片，请重新对准后再试。" : reason;
        changed();
    }

    void endOpticalCapture(long attempt) {
        OpticalCapture view = opticalCapture(attempt);
        if (view == null) return;
        optical = null;
        File dir = opticalDirectory(view);
        files.execute(() -> {
            // Only this capture's decoded source and generated geometry live in its private directory.
            for (String name : new String[]{"photo.jpg", "scene.json", "scene.splat"}) {
                try { Files.deleteIfExists(new File(dir, name).toPath()); } catch (IOException ignored) {}
            }
            try { Files.deleteIfExists(dir.toPath()); } catch (IOException ignored) {}
        });
        changed();
    }

    void importOpticalPhoto(long attempt, byte[] jpeg, Consumer<String> completion) {
        OpticalCapture view = opticalCapture(attempt);
        if (view == null || view.saving || view.photo != null) { completion.accept("本次拾取已结束或正在处理。"); return; }
        view.saving = true;
        int request = ++view.request;
        view.note = "正在读取刚确认的照片区域…";
        changed();
        File dir = opticalDirectory(view);
        files.execute(() -> {
            try {
                if (optical != view) throw new IOException("本次拾取已结束");
                PortalPhoto crop = LocalPhotoScene.saveCrop(this, dir, jpeg, generations.incrementAndGet());
                main.post(() -> {
                    if (optical != view || view.request != request) { completion.accept("本次拾取已结束。"); return; }
                    view.photo = crop;
                    view.saving = false;
                    view.note = "照片已就绪，正在头显上生成空间场景。";
                    changed();
                    completion.accept(null);
                    if (optical == view) files.execute(() -> reconstructOptical(view, crop, dir));
                });
            } catch (IOException | RuntimeException invalid) {
                main.post(() -> {
                    String note = "未能读取这次裁取的照片，请重新对准后再试。";
                    if (optical == view && view.request == request) failOpticalCapture(attempt, note);
                    completion.accept(note);
                });
            }
        });
    }

    private void reconstructOptical(OpticalCapture view, PortalPhoto crop, File dir) {
        boolean ready;
        try {
            LocalPhotoScene.reconstruct(this, crop, dir, () -> optical != view);
            ready = true;
        } catch (IOException | RuntimeException failure) { ready = false; }
        boolean hasScene = ready;
        main.post(() -> {
            if (optical != view || view.photo != crop) return;
            if (hasScene) view.photo = crop.withGeometry(dir.getPath());
            view.note = hasScene ? "眼前照片已在头显上生成空间场景。" : "这次空间重建未完成，仍可拿取刚裁下的照片。";
            changed();
        });
    }

    void requestReconstruction() {
        PortalPhoto selected = photo;
        RelayApi.Session pair = session;
        if (selected == null) return;
        if (pair == null || selected.windowCrop || retainedPhonePhoto || direct && selected.remoteId == null) {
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
        String sample = retainedPhonePhoto ? remoteSample : null;
        sceneNote = "正在头显上生成空间场景…";
        changed();
        files.execute(() -> {
            try {
                File root = new File(getCacheDir(), "local-scenes");
                File dir = new File(root, Long.toString(selected.generation));
                if (sample == null || !LocalPhotoScene.copySample(this, sample, dir)) {
                    LocalPhotoScene.reconstruct(this, selected, dir, () -> selectedGeneration != selected.generation);
                }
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

    private void showPhoneFrame(HeldPhonePhoto.Frame frame) {
        photo = frame.photo;
        remoteSample = frame.sample;
        sceneNote = frame.note;
        resetMotion();
        serverMotion(frame.seq, frame.state);
        changed();
        if (retainedPhonePhoto && photo.geometry == null) reconstructHere();
    }

    PortalPhoto heldPhotoNeedingGeometry() {
        return heldWithoutScene;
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
                                if (photo != null && photo.remoteId != null && photo.geometry == null
                                        && (handSelection.held() || phase == 2)) heldWithoutScene = photo;
                                HeldPhonePhoto.Frame frame = new HeldPhonePhoto.Frame(received, replySeq, state);
                                if (handSelection.defer(frame)) changed();
                                else showPhoneFrame(frame);
                            });
                            previousId = id;
                            loadedGeometry = null;
                            prune(root, "", 6, heldPhotoDirectory);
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
                                if (!phonePending) connectionNote = connectedPhone == null ? "手机可以继续投送下一张。"
                                        : "已连接「" + connectedPhone + "」，手机换图后会自动同步。";
                                HeldPhonePhoto.Frame pending = handSelection.pending(id);
                                if (pending != null) {
                                    if (ready) {
                                        pending.photo = pending.photo.withGeometry(local.getPath());
                                        pending.sample = job.optString("sampleId", null);
                                    }
                                    pending.seq = replySeq;
                                    pending.state = state;
                                    pending.note = note;
                                } else if (photo != null && id.equals(photo.remoteId)) {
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
                            clearPhonePhoto(false);
                            if (photo == null) sceneNote = "等待手机投送下一张照片。";
                            changed();
                        });
                    } else if (reconnecting || seq == 0) {
                        boolean recovered = reconnecting;
                        main.post(() -> {
                            if (session == pair && !phonePending && (recovered || "正在恢复中继连接…".equals(connectionNote))) {
                                connectionNote = connectedPhone != null ? "已连接「" + connectedPhone + "」，等待手机选图。"
                                        : direct ? NEARBY_HINT : PAIRING_HINT;
                                changed();
                            }
                        });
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
                        if (session == pair && !phonePending) { connectionNote = "连接中断，正在重试…"; changed(); }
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
        if (optical == null && newPhase != phase && newPhase > 0) audio.cue(newPhase == 1 ? "grab" : "release", px * 2 - 1);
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
        if (handSelection.held() || awaitingGesture != 0 || serverMotion == null) return;
        String name = serverMotion.optString("phase", "staged");
        int stage = name.equals("placed") ? 2 : name.equals("lifted") ? 1 : 0;
        setPhase(stage, unit(serverMotion.optDouble("x", .5)), unit(serverMotion.optDouble("y", .5)),
                stage == 2 ? 1 : unit(serverMotion.optDouble("progress")));
        refreshMotion = 0;
    }

    void localGesture(long generation, String action, float px, float py, float amount) {
        int stage;
        switch (action) {
            case "lift", "move" -> stage = 1;
            case "drop", "place" -> { action = "drop"; stage = 2; }
            case "cancel", "reset", "replay" -> stage = 0;
            default -> { return; }
        }
        OpticalCapture view = optical;
        if (view != null) {
            // Camera geometry has no room ID. A delayed network or gallery gesture cannot acquire this crop.
            if (view.photo == null || view.photo.generation != generation) return;
            if (view.phase != stage && stage > 0) audio.cue(stage == 1 ? "grab" : "release", unit(px) * 2 - 1);
            view.phase = stage;
            view.x = unit(px);
            view.y = unit(py);
            view.progress = stage == 2 ? 1 : unit(amount);
            changed();
            return;
        }
        PortalPhoto selected = photo;
        if (selected == null || selected.generation != generation) return;
        boolean regrab = phase == 2 && "lift".equals(action);
        if (stage == 1) {
            if (heldWithoutScene != null && heldWithoutScene.generation != generation) heldWithoutScene = null;
            handSelection.hold();
            if (selected.remoteId != null) heldPhotoDirectory = new File(selected.image).getParentFile();
        }
        setPhase(stage, unit(px), unit(py), stage == 2 ? 1 : unit(amount));
        changed();
        RelayApi.Session pair = session;
        if (pair != null && selected.remoteId != null && selected.remoteId.equals(desiredRemoteId)) {
            awaitingGesture = ++nextGesture;
            gestures.offer(new GestureQueue.Event(pair, generation, awaitingGesture, selected.remoteId, action, x, y, progress), regrab);
        }
        if (stage != 1) {
            // Submit the original object's release to XR before publishing the sender's latest candidate.
            HeldPhonePhoto.Frame next = handSelection.release();
            if (next != null) showPhoneFrame(next);
        }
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
        prune(directory, prefix, keep, null);
    }

    private static void prune(File directory, String prefix, int keep, File preserve) {
        File[] entries = directory.listFiles(f -> f.getName().startsWith(prefix));
        if (entries == null || entries.length <= keep) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = keep; i < entries.length; i++) {
            File entry = entries[i];
            if (entry.equals(preserve)) continue;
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
