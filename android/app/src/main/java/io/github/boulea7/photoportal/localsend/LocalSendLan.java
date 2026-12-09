package io.github.boulea7.photoportal.localsend;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import io.github.boulea7.photoportal.direct.DirectHost;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;

/** Pin every request to a peer on the current physical LAN, including manually entered links. */
final class LocalSendLan {
    static final int PORT = 53317;
    private static final String GROUP = "224.0.0.167";

    static URI address(String input) throws IOException {
        String text = input == null ? "" : input.trim();
        boolean hasScheme = text.contains("://");
        try {
            URI uri = URI.create(hasScheme ? text : "http://" + text);
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost();
            if (host == null || !(scheme.equals("http") || scheme.equals("https"))
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) throw new IllegalArgumentException();
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            if (!validHost(host)) throw new IllegalArgumentException();
            int port = uri.getPort() >= 0 ? uri.getPort() : !hasScheme ? PORT : scheme.equals("https") ? 443 : 80;
            return new URI(scheme, null, host, port, null, null, null);
        } catch (IllegalArgumentException | java.net.URISyntaxException invalid) {
            throw new LocalSendClient.Problem("请输入手机 LocalSend 显示的局域网分享地址。");
        }
    }

    private static boolean validHost(String host) throws IOException {
        if (host.endsWith(".local")) return host.length() <= 253 && host.matches("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?[.])+local");
        InetAddress ip;
        if (host.contains(":")) {
            if (!host.matches("[a-f0-9:]+")) return false;
            ip = InetAddress.getByName(host);
        } else {
            String[] parts = host.split("[.]", -1);
            if (parts.length != 4) return false;
            byte[] bytes = new byte[4];
            for (int i = 0; i < parts.length; i++) {
                if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
                int n = Integer.parseInt(parts[i]);
                if (n > 255) return false;
                bytes[i] = (byte) n;
            }
            ip = InetAddress.getByAddress(bytes);
        }
        byte[] bytes = ip.getAddress();
        return !ip.isLoopbackAddress() && (ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                || bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc
                || bytes.length == 4 && bytes[0] == 100 && (bytes[1] & 0xc0) == 0x40);
    }

    static LocalSendClient connect(Context context, String input) throws IOException {
        URI uri = address(input);
        DirectHost.LanLink link = DirectHost.lanAddress(context);
        for (InetAddress ip : link.network.getAllByName(uri.getHost())) {
            if (onLink(context, link, ip)) {
                return client(context, link, uri.getScheme(), ip, uri.getPort(), uri.getHost());
            }
        }
        throw new LocalSendClient.Problem("此地址不在头显当前的局域网内。请检查双方 Wi-Fi。");
    }

    private static boolean onLink(Context app, DirectHost.LanLink preferred, InetAddress peer) {
        // The selected Wi-Fi may have both an IPv4 subnet and an IPv6 prefix.
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        LinkProperties properties = manager == null ? null : manager.getLinkProperties(preferred.network);
        if (properties == null) return false;
        for (LinkAddress local : properties.getLinkAddresses()) {
            if (local.getAddress().equals(peer)) return false;
        }
        for (LinkAddress local : properties.getLinkAddresses()) {
            if (new DirectHost.LanLink(preferred.network, local.getAddress(), local.getPrefixLength()).canReach(peer)) return true;
        }
        return false;
    }

    static String origin(String scheme, InetAddress ip, int port) {
        String host = ip.getHostAddress();
        return scheme + "://" + (ip instanceof Inet4Address ? host : "[" + host + "]") + ":" + port;
    }

    private static LocalSendClient client(Context app, DirectHost.LanLink link, String scheme, InetAddress ip, int port, String identity) {
        String base = origin(scheme, ip, port);
        return new LocalSendClient(path -> {
            DirectHost.LanLink current = DirectHost.lanAddress(app);
            if (!current.network.equals(link.network) || !onLink(app, current, ip)) throw new LocalSendClient.Problem("当前局域网已改变，请重新选择手机。");
            // The numeric origin prevents a second DNS lookup from switching the destination.
            HttpURLConnection http = (HttpURLConnection) link.network.openConnection(new URL(base + path), Proxy.NO_PROXY);
            if (http instanceof HttpsURLConnection tls && identity.endsWith(".local")) {
                // Keep the system certificate trust and verify the exact name from the user's link.
                HostnameVerifier platformVerifier = tls.getHostnameVerifier();
                tls.setHostnameVerifier((numericAddress, session) -> platformVerifier.verify(identity, session));
            }
            return http;
        });
    }

    /** Listens on the selected interface only while the LocalSend source panel is open. */
    static final class Browser implements Runnable, AutoCloseable {
        private final Context app;
        private final Consumer<List<LocalSendImport.Device>> found;
        private final Consumer<String> unavailable;
        private final Map<String, Candidate> candidates = new LinkedHashMap<>();
        private volatile boolean closed;
        private volatile MulticastSocket socket;
        private volatile LocalSendClient probe;

        Browser(Context app, Consumer<List<LocalSendImport.Device>> found, Consumer<String> unavailable) {
            this.app = app;
            this.found = found;
            this.unavailable = unavailable;
        }

        @Override public void run() {
            WifiManager.MulticastLock lock = null;
            try {
                DirectHost.LanLink link = DirectHost.lanAddress(app);
                if (!(link.address instanceof Inet4Address)) throw new LocalSendClient.Problem("此网络无法发现 LocalSend，请输入手机上的分享地址。");
                NetworkInterface iface = NetworkInterface.getByInetAddress(link.address);
                if (iface == null) throw new LocalSendClient.Problem("请连接与手机相同的 Wi-Fi。");
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi != null) {
                    lock = wifi.createMulticastLock("PhotoPortal.LocalSend");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
                try (MulticastSocket group = new MulticastSocket(null)) {
                    socket = group;
                    if (closed) return;
                    group.setReuseAddress(true);
                    link.network.bindSocket(group);
                    group.bind(new InetSocketAddress(PORT));
                    group.setSoTimeout(900);
                    group.joinGroup(new InetSocketAddress(InetAddress.getByName(GROUP), PORT), iface);
                    byte[] bytes = new byte[4097];
                    long nextNetworkCheck = 0;
                    while (!closed) {
                        DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
                        try { group.receive(packet); record(link, packet); }
                        catch (SocketTimeoutException tick) { /* Recheck existing announcements during idle periods. */ }
                        long now = SystemClock.elapsedRealtime();
                        if (now >= nextNetworkCheck) {
                            DirectHost.LanLink current = DirectHost.lanAddress(app);
                            if (!current.network.equals(link.network) || !current.address.equals(link.address)) throw new LocalSendClient.Problem("局域网已改变，请刷新设备列表。");
                            nextNetworkCheck = now + 4000;
                        }
                        update(link, now);
                    }
                }
            } catch (Exception failure) {
                if (!closed) {
                    found.accept(Collections.emptyList());
                    unavailable.accept("此网络暂时无法自动发现。可输入手机上的 LocalSend 分享地址。");
                }
            } finally {
                socket = null;
                if (lock != null && lock.isHeld()) lock.release();
            }
        }

        private void record(DirectHost.LanLink link, DatagramPacket packet) {
            if (packet.getLength() > 4096 || !link.canReach(packet.getAddress())) return;
            try {
                JSONObject json = new JSONObject(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                LocalSendClient.Peer announcement = new LocalSendClient.Peer(json);
                String scheme = json.getString("protocol");
                int port = json.getInt("port");
                if (!(scheme.equals("http") || scheme.equals("https")) || port < 1 || port > 65535) return;
                String key = origin(scheme, packet.getAddress(), port);
                Candidate old = candidates.get(key);
                if (old == null || !announcement.fingerprint.equals(old.fingerprint)) {
                    if (old == null && candidates.size() >= 24) return;
                    old = new Candidate(packet.getAddress(), scheme, port, announcement.fingerprint);
                    candidates.put(key, old);
                }
                old.lastSeen = SystemClock.elapsedRealtime();
            } catch (Exception unrelated) { /* Ignore other multicast applications and malformed datagrams. */ }
        }

        private void update(DirectHost.LanLink link, long now) {
            boolean changed = candidates.values().removeIf(c -> now - c.lastSeen > 120000);
            for (Candidate next : candidates.values()) {
                if (closed || now < next.nextCheck) continue;
                next.nextCheck = now + 8000;
                LocalSendImport.Device current = null;
                try (LocalSendClient client = client(app, link, next.scheme, next.ip, next.port, next.ip.getHostAddress())) {
                    probe = client;
                    if (closed) return;
                    LocalSendClient.Peer peer = client.inspect();
                    if (peer.sharing && peer.fingerprint.equals(next.fingerprint)) {
                        current = new LocalSendImport.Device(peer.alias, origin(next.scheme, next.ip, next.port), peer.fingerprint);
                        next.lastSeen = now;
                    }
                } catch (Exception unavailable) { /* A normal LocalSend receiver need not offer any files. */ }
                finally { probe = null; }
                if (current != null || next.available != null) changed = true;
                next.available = current;
                break; // Keep reception responsive when several devices announce together.
            }
            if (changed && !closed) {
                List<LocalSendImport.Device> output = new ArrayList<>();
                for (Candidate candidate : candidates.values()) if (candidate.available != null) output.add(candidate.available);
                output.sort(Comparator.comparing(d -> d.name, String.CASE_INSENSITIVE_ORDER));
                found.accept(output);
            }
        }

        @Override public void close() {
            closed = true;
            MulticastSocket listener = socket;
            if (listener != null) listener.close();
            LocalSendClient active = probe;
            if (active != null) active.close();
        }
    }

    private static final class Candidate {
        final InetAddress ip;
        final String scheme, fingerprint;
        final int port;
        long lastSeen, nextCheck;
        LocalSendImport.Device available;

        Candidate(InetAddress ip, String scheme, int port, String fingerprint) {
            this.ip = ip; this.scheme = scheme; this.port = port; this.fingerprint = fingerprint;
        }
    }
}
