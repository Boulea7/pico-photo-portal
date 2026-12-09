package io.github.boulea7.photoportal.localsend;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.net.ssl.SSLException;

/** Main-thread state for the spatial LocalSend panel; closing the panel withdraws its network interests. */
public final class LocalSendImport implements AutoCloseable {
    private static final String DEVICE_HELP = "在手机 LocalSend 选择照片并开启「通过链接分享」。也可输入手机上的分享地址。";
    public enum Phase { DEVICES, APPROVAL, PIN, PHOTOS, IMPORTING, DONE }

    public interface Receiver {
        void accept(String mime, byte[] image, Consumer<String> completion);
    }

    public static final class Device {
        public final String name, address;
        private final String fingerprint;
        Device(String name, String address, String fingerprint) {
            this.name = name; this.address = address; this.fingerprint = fingerprint;
        }
    }

    private final Context app;
    private final Receiver receiver;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool(task -> {
        Thread worker = new Thread(task, "photoportal-localsend");
        worker.setDaemon(true);
        return worker;
    });
    private boolean closed;
    private Phase phase = Phase.DEVICES;
    private String note = "";
    private List<Device> devices = Collections.emptyList();
    private LocalSendLan.Browser browser;
    private long browseGeneration;
    private Attempt attempt;
    private LocalSendClient.Peer peer;
    private LocalSendClient.Session session;

    public LocalSendImport(Context context, Receiver receiver, Runnable changed) {
        this.app = context.getApplicationContext();
        this.receiver = receiver;
        this.changed = changed;
    }

    public Phase phase() { return phase; }
    public String note() { return note; }
    public List<Device> devices() { return devices; }
    public List<LocalSendClient.Photo> photos() { return session == null ? Collections.emptyList() : session.photos; }

    public void start() { if (!closed && browser == null && attempt == null) backToDevices(); }

    public void backToDevices() {
        if (!closed) browse(DEVICE_HELP);
    }

    private void browse(String message) {
        clearSource();
        devices = Collections.emptyList();
        long generation = ++browseGeneration;
        browser = new LocalSendLan.Browser(app, result -> main.post(() -> {
            if (closed || generation != browseGeneration) return;
            devices = Collections.unmodifiableList(new ArrayList<>(result));
            changed.run();
        }), error -> main.post(() -> {
            if (!closed && generation == browseGeneration && note.equals(DEVICE_HELP)) set(Phase.DEVICES, error);
        }));
        io.execute(browser);
        set(Phase.DEVICES, message);
    }

    public void request(Device selected) {
        if (closed || phase != Phase.DEVICES || selected == null) return;
        for (Device device : devices) {
            if (device.address.equals(selected.address) && device.fingerprint.equals(selected.fingerprint)) {
                connect(device.address, device.fingerprint);
                return;
            }
        }
        set(Phase.DEVICES, "该设备已离开，请刷新或输入手机上的分享地址。");
    }

    public void connect(String address) {
        if (!closed && phase == Phase.DEVICES) connect(address, null);
    }

    private void connect(String address, String fingerprint) {
        clearSource();
        Attempt next = new Attempt();
        attempt = next;
        set(Phase.APPROVAL, "正在检查 LocalSend 分享…");
        io.execute(() -> {
            try {
                LocalSendClient client = LocalSendLan.connect(app, address);
                if (!next.attach(client)) { client.close(); return; }
                LocalSendClient.Peer found = client.inspect();
                if (!found.sharing) throw new LocalSendClient.Problem("此设备尚未通过链接分享照片。请在手机 LocalSend 开启分享。");
                if (fingerprint != null && !fingerprint.equals(found.fingerprint)) throw new LocalSendClient.Problem("分享设备已改变，请重新选择。");
                main.post(() -> {
                    if (attempt != next || closed) return;
                    peer = found;
                    prepare(null);
                });
            } catch (Exception problem) { fail(next, problem); }
        });
    }

    public void submitPin(String pin) {
        if (closed || phase != Phase.PIN || pin == null || pin.isEmpty() || pin.length() > 128) return;
        prepare(pin);
    }

    public void refreshPhotos() {
        if (!closed && (phase == Phase.PHOTOS || phase == Phase.DONE)) prepare(null);
    }

    private void prepare(String pin) {
        Attempt current = attempt;
        LocalSendClient.Peer expected = peer;
        LocalSendClient.Session previous = session;
        set(Phase.APPROVAL, "正在向 " + expected.alias + " 请求分享清单。如手机提示，请在 LocalSend 点允许。");
        io.execute(() -> {
            try {
                LocalSendClient.Session result = current.client.prepare(expected, pin, previous);
                main.post(() -> {
                    if (attempt != current || closed) return;
                    session = result;
                    set(Phase.PHOTOS, result.photos.isEmpty() ? "分享中没有可导入的照片。请选择 12 MiB 以内的 JPEG、PNG 或 WebP。"
                            : "从 " + expected.alias + " 的分享中选择一张照片。");
                });
            } catch (Exception problem) { fail(current, problem); }
        });
    }

    public void choose(LocalSendClient.Photo photo) {
        if (closed || !(phase == Phase.PHOTOS || phase == Phase.DONE) || !photos().contains(photo)) return;
        Attempt current = attempt;
        LocalSendClient.Session selectedSession = session;
        set(Phase.IMPORTING, "正在导入 " + photo.name + "…");
        io.execute(() -> {
            try {
                byte[] image = current.client.download(selectedSession, photo);
                main.post(() -> {
                    if (attempt != current || closed) return;
                    receiver.accept(photo.mime, image, error -> main.post(() -> {
                        if (attempt != current || closed) return;
                        if (error == null) set(Phase.DONE, "头显已收到 " + photo.name + "。");
                        else set(Phase.PHOTOS, error);
                    }));
                });
            } catch (Exception problem) { fail(current, problem); }
        });
    }

    private void fail(Attempt source, Exception failure) {
        main.post(() -> {
            if (attempt != source || closed) return;
            if (failure instanceof LocalSendClient.Status status && status.code == 401 && peer != null) {
                set(Phase.PIN, status.getMessage());
            } else {
                browse(messageFor(failure));
            }
        });
    }

    private static String messageFor(Exception failure) {
        if (failure instanceof LocalSendClient.Status || failure instanceof LocalSendClient.Problem) return failure.getMessage();
        if (failure instanceof SSLException) return "无法验证此 HTTPS 分享的证书。请核对手机 LocalSend 显示的分享链接。";
        if (failure instanceof SocketTimeoutException) return "手机没有及时回应。请检查 Wi-Fi 和手机上的 LocalSend 请求，再重试。";
        if (failure instanceof JSONException) return "此地址没有返回有效的 LocalSend v2 分享信息。";
        return "无法连接，请检查手机仍在分享，并确认两台设备可在同一 Wi-Fi 互访。";
    }

    private void set(Phase next, String message) {
        phase = next;
        note = message;
        changed.run();
    }

    private void clearSource() {
        ++browseGeneration;
        if (browser != null) {
            LocalSendLan.Browser old = browser;
            browser = null;
            io.execute(old::close);
        }
        if (attempt != null) {
            Attempt old = attempt;
            attempt = null;
            io.execute(old::close);
        }
        session = null;
        peer = null;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        clearSource();
        io.shutdown();
    }

    private static final class Attempt {
        volatile LocalSendClient client;
        boolean cancelled;
        synchronized boolean attach(LocalSendClient connection) {
            if (cancelled) return false;
            client = connection;
            return true;
        }
        void close() {
            LocalSendClient connection;
            synchronized (this) { cancelled = true; connection = client; }
            if (connection != null) connection.close();
        }
    }
}
