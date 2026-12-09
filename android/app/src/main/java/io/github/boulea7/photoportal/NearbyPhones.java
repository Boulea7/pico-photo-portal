package io.github.boulea7.photoportal;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;

import io.github.boulea7.photoportal.direct.DirectHost;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;

/** Browses foreground phone senders on the same link as the headset's direct receiver. */
final class NearbyPhones {
    static final class Phone {
        final String key, name, service, route, browserId;
        final InetAddress address;
        final int port, servicePort;
        private final Object advertisement;

        Phone(String key, NsdServiceInfo advertisement, InetAddress address) {
            this.key = key;
            this.advertisement = advertisement;
            name = displayName(advertisement.getServiceName(), "手机");
            service = advertisement.getServiceName();
            route = "";
            byte[] announced = advertisement.getAttributes().get("browserId");
            String id = announced == null || announced.length != 24 ? "" : new String(announced, StandardCharsets.US_ASCII);
            browserId = id.matches("[A-Za-z0-9_-]{24}") ? id : "";
            this.address = address;
            port = servicePort = advertisement.getPort();
        }

        Phone(String key, String name, String service, int servicePort, String route, InetAddress address, int port) {
            this.key = key;
            this.name = name;
            this.service = service;
            this.servicePort = servicePort;
            this.route = route;
            this.browserId = route.substring(route.lastIndexOf('/') + 1);
            this.address = address;
            this.port = port;
            this.advertisement = this;
        }

        boolean sameEndpoint(Phone other) {
            if (other == null || !address.equals(other.address) || servicePort != other.servicePort) return false;
            return !browserId.isEmpty() && !other.browserId.isEmpty() ? browserId.equals(other.browserId) : service.equals(other.service);
        }

        boolean sameDirectoryRow(Phone other) {
            return other != null && key.equals(other.key) && name.equals(other.name) && service.equals(other.service)
                    && route.equals(other.route) && sameEndpoint(other);
        }

        boolean sameAdvertisement(Phone other) {
            return other != null && advertisement == other.advertisement;
        }
    }

    static String displayName(String value, String fallback) {
        String clean = value == null ? "" : value.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        if (clean.isEmpty()) return fallback;
        return clean.substring(0, clean.offsetByCodePoints(0, Math.min(64, clean.codePointCount(0, clean.length()))));
    }

    static boolean sameLink(DirectHost.LanLink a, DirectHost.LanLink b) {
        if (a == null || b == null) return a == b;
        return Objects.equals(a.network, b.network) && a.address.equals(b.address) && a.prefixLength == b.prefixLength;
    }

    private final Context app;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RelayDiscovery discovery;
    private final ConnectivityManager connectivity;
    private final Runnable refreshLink = this::refreshLink;
    private WifiManager.MulticastLock multicast;
    private ConnectivityManager.NetworkCallback callback;
    private boolean active;
    private DirectHost.LanLink link;

    NearbyPhones(Context app, Runnable changed) {
        this.app = app;
        this.changed = changed;
        connectivity = app.getSystemService(ConnectivityManager.class);
        discovery = new RelayDiscovery(app, "_pp-phone._tcp.", () -> main.post(changed));
    }

    boolean active() { return active; }
    DirectHost.LanLink link() { return link; }

    void start() {
        if (active) return;
        active = true;
        try {
            if (Build.VERSION.SDK_INT < 33 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) < 7) {
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi != null) {
                    multicast = wifi.createMulticastLock("PhotoPortalNearbyPhones");
                    multicast.setReferenceCounted(false);
                    multicast.acquire();
                }
            }
        } catch (RuntimeException unavailable) { multicast = null; }
        if (connectivity != null) {
            callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { scheduleRefresh(); }
                @Override public void onLost(Network network) { scheduleRefresh(); }
                @Override public void onLinkPropertiesChanged(Network network, LinkProperties links) { scheduleRefresh(); }
            };
            try {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build();
                connectivity.registerNetworkCallback(request, callback, main);
            } catch (RuntimeException unavailable) { callback = null; }
        }
        refreshLink();
    }

    private void scheduleRefresh() {
        main.removeCallbacks(refreshLink);
        if (active) main.post(refreshLink);
    }

    private void refreshLink() {
        if (!active) return;
        DirectHost.LanLink next = null;
        try { next = DirectHost.lanAddress(app); } catch (IOException | RuntimeException unavailable) { }
        if (!sameLink(link, next)) {
            discovery.stop();
            link = next;
            if (next != null) discovery.start(next.network);
        }
        changed.run();
    }

    void stop() {
        if (!active) return;
        active = false;
        main.removeCallbacks(refreshLink);
        if (callback != null) {
            try { connectivity.unregisterNetworkCallback(callback); } catch (RuntimeException unavailable) { }
            callback = null;
        }
        discovery.stop();
        if (multicast != null) {
            try { multicast.release(); } catch (RuntimeException unavailable) { }
            multicast = null;
        }
        link = null;
    }

    List<Phone> phones() {
        List<Phone> phones = new ArrayList<>();
        if (!active || link == null) return phones;
        for (Map.Entry<String, NsdServiceInfo> entry : discovery.endpoints().entrySet()) {
            NsdServiceInfo service = entry.getValue();
            InetAddress peer = RelayDiscovery.peerOnLink(service, link);
            if (peer != null) phones.add(new Phone(entry.getKey(), service, peer));
        }
        phones.sort(Comparator.comparing(p -> p.name));
        return phones;
    }

    boolean current(Phone phone) {
        return phones().stream().anyMatch(phone::sameAdvertisement);
    }

    /** One non-retrying unicast request. Disconnecting revokes its empty room even when the phone answers late. */
    static final class Request {
        private HttpURLConnection connection;
        private boolean cancelled;
        private boolean singlePhoto;
        boolean singlePhoto() { return singlePhoto; }

        NearbyPhonePull invite(DirectHost.LanLink link, Phone phone, RelayApi.Session session, String headsetName,
                               JSONArray samples) throws IOException, JSONException {
            if (!link.canReach(phone.address)) throw new IOException("手机已离开当前网络");
            // The receiver verifies that the socket peer is the exact numeric address in the invitation.
            // Asking the kernel for the source sends no datagram and avoids sharing a grant on an ambiguous route.
            try (DatagramSocket route = new DatagramSocket(null)) {
                link.network.bindSocket(route);
                route.connect(new InetSocketAddress(phone.address, phone.port));
                if (!link.address.equals(route.getLocalAddress())) throw new IOException("手机不在直连网卡上");
            }
            String literal = phone.address.getHostAddress();
            String host = literal.contains(":") ? "[" + literal.replace("%", "%25") + "]" : literal;
            String origin = "http://" + host + ":" + phone.port;
            URL target = new URL(origin + phone.route + "/v1/connect");
            HttpURLConnection http = (HttpURLConnection) link.network.openConnection(target, Proxy.NO_PROXY);
            String token = exchange(http, session, headsetName, samples);
            return token == null ? null : new NearbyPhonePull(link.network, origin, phone.route, token, singlePhoto);
        }

        String exchange(HttpURLConnection http, RelayApi.Session session, String headsetName, JSONArray samples) throws IOException, JSONException {
            try {
                synchronized (this) {
                    if (cancelled) throw new IOException("邀请已取消");
                    connection = http;
                }
                byte[] body = new JSONObject().put("version", 1).put("headsetName", displayName(headsetName, "PICO"))
                        .put("origin", session.origin).put("id", session.id).put("phoneToken", session.phoneToken)
                        .put("delivery", "pull").put("samples", samples)
                        .toString().getBytes(StandardCharsets.UTF_8);
                http.setInstanceFollowRedirects(false);
                http.setUseCaches(false);
                http.setConnectTimeout(4500);
                http.setReadTimeout(55_000);
                http.setRequestMethod("POST");
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/json");
                http.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = http.getOutputStream()) { out.write(body); }
                int status = http.getResponseCode();
                if (status != 200) throw new RelayApi.StatusException(status);
                try (InputStream in = http.getInputStream()) {
                    ByteArrayOutputStream reply = new ByteArrayOutputStream();
                    RelayApi.copy(in, reply, 2048);
                    JSONObject accepted = new JSONObject(reply.toString("UTF-8"));
                    if (!"accepted".equals(accepted.optString("status"))) throw new IOException("未收到手机确认");
                    String delivery = accepted.optString("delivery", "push");
                    if ("push".equals(delivery)) return null;
                    String token = accepted.optString("pullToken");
                    if (!"pull".equals(delivery) || !token.matches("[A-Za-z0-9_-]{43}")) throw new IOException("无效的手机授权");
                    singlePhoto = Boolean.TRUE.equals(accepted.opt("singlePhoto"));
                    return token;
                }
            } finally {
                synchronized (this) { connection = null; }
                http.disconnect();
            }
        }

        void cancel(Executor cleanup) {
            HttpURLConnection http;
            synchronized (this) { cancelled = true; http = connection; }
            if (http != null) cleanup.execute(http::disconnect);
        }
    }
}
