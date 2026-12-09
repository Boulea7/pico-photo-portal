package io.github.boulea7.photoportal;

import android.content.SharedPreferences;
import android.net.Network;
import android.os.Handler;
import android.os.SystemClock;
import io.github.boulea7.photoportal.direct.DirectHost;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Lists consenting browser phones through the verified Mac's public HTTP port when individual Bonjour records are unavailable. */
final class BrowserPhoneDirectory {
    static final class Host {
        final Network network;
        final InetAddress address;
        final int port;
        final String origin, page, advertisedName;

        Host(Network network, InetAddress address, int port, String page) {
            this(network, address, port, page, null);
        }

        Host(Network network, InetAddress address, int port, String page, byte[] hostTxt) {
            this.network = network;
            this.address = address;
            this.port = port;
            this.page = page;
            advertisedName = BrowserSenderPage.localName(hostTxt);
            String literal = address.getHostAddress();
            origin = "http://" + (literal.contains(":") ? "[" + literal.split("%", 2)[0] + "]" : literal) + ":" + port;
        }
    }

    private final Handler main;
    private final Executor work;
    private final Runnable changed;
    private final SharedPreferences preferences;
    private final int bootCount;
    private final Runnable poll = this::poll;
    private Map<String, NearbyPhones.Phone> phones = new LinkedHashMap<>();
    private RelayDiscovery relays;
    private DirectHost.LanLink link;
    private Host manual;
    private long generation, manualChecked, saveRequest;
    static final String SAVED = "browserRelay";
    static final String VERIFIED_PEER = "browserRelayLastVerified";
    private static final String PREFIX = "/api/nearby/phones/";

    BrowserPhoneDirectory(Handler main, Executor work, SharedPreferences preferences, Runnable changed) {
        this(main, work, preferences, changed, -1);
    }

    BrowserPhoneDirectory(Handler main, Executor work, SharedPreferences preferences, Runnable changed, int bootCount) {
        this.main = main;
        this.work = work;
        this.preferences = preferences;
        this.changed = changed;
        this.bootCount = bootCount;
    }

    void configure(RelayDiscovery discovery, DirectHost.LanLink current) {
        if (relays == discovery && NearbyPhones.sameLink(link, current)) return;
        relays = discovery;
        link = current;
        restart();
    }

    private void restart() {
        generation++;
        main.removeCallbacks(poll);
        phones = new LinkedHashMap<>();
        manual = null;
        manualChecked = 0;
        if (link != null) main.post(poll);
    }

    static boolean validRoute(String path) { return path != null && path.matches("/api/nearby/phones/[a-zA-Z0-9_-]{24}"); }

    static String normalize(String input) {
        String text = input.trim();
        URI uri = URI.create(text.contains("://") ? text : "http://" + text);
        String path = uri.getRawPath();
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(path.isEmpty() || path.equals("/") || path.equals("/nearby") || path.equals("/nearby/"))) {
            throw new IllegalArgumentException("请输入同一局域网电脑的拾景网址");
        }
        String normalized = RelayApi.origin("http://" + uri.getRawAuthority());
        String hostname = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (hostname.equals("localhost") || hostname.startsWith("127.") || hostname.equals("[::1]")) {
            throw new IllegalArgumentException("请输入电脑在局域网中的地址");
        }
        return normalized;
    }

    static Host announcedHost(DirectHost.LanLink link, List<Host> announced, String name, int port) throws IOException {
        Host match = null;
        for (Host candidate : announced) {
            if (candidate.port != port || !name.equalsIgnoreCase(candidate.advertisedName)
                    || !Objects.equals(link.network, candidate.network) || !link.canReach(candidate.address)) continue;
            if (match != null && !match.address.equals(candidate.address)) throw new IOException("当前网络有多个同名电脑，请使用电脑的局域网 IP。");
            match = candidate;
        }
        return match;
    }

    private static Host verifyAddress(DirectHost.LanLink link, String origin, String name, int port, InetAddress address, List<Host> announced) {
        if (!link.canReach(address)) return null;
        if (name != null) {
            for (Host peer : announced) {
                if (Objects.equals(peer.network, link.network) && peer.port == port && peer.address.equals(address)
                        && peer.advertisedName != null && !name.equalsIgnoreCase(peer.advertisedName)) return null;
            }
        }
        try {
            String page = BrowserSenderPage.verify(link.network, address, port, null, name);
            if (page != null) return new Host(link.network, address, port, name == null ? page : origin + "/nearby/");
        } catch (IOException | JSONException unavailable) { }
        return null;
    }

    private static Host verifySaved(DirectHost.LanLink link, String origin, List<Host> announced, Host hint) throws IOException {
        URI uri = URI.create(normalize(origin));
        String host = uri.getHost().replace("[", "").replace("]", "");
        String name = BrowserSenderPage.localName(host.getBytes(StandardCharsets.US_ASCII));
        int port = uri.getPort();
        Set<InetAddress> current = new LinkedHashSet<>();
        if (name != null) {
            Host registered = announcedHost(link, announced, name, port);
            if (registered != null) {
                current.add(registered.address);
                Host verified = verifyAddress(link, origin, name, port, registered.address, announced);
                if (verified != null) return verified;
            }
        }
        Set<InetAddress> addresses = new LinkedHashSet<>();
        try { Collections.addAll(addresses, link.network.getAllByName(host)); } catch (java.net.UnknownHostException unavailable) { }
        for (InetAddress address : addresses) {
            if (!link.canReach(address) || !current.add(address)) continue;
            Host verified = verifyAddress(link, origin, name, port, address, announced);
            if (verified != null) return verified;
        }
        if (name != null) {
            // B3110's system resolver can answer Bonjour even when Network.getAllByName has no record.
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (!link.canReach(address) || !current.add(address)) continue;
                    Host verified = verifyAddress(link, origin, name, port, address, announced);
                    if (verified != null) return verified;
                }
            } catch (java.net.UnknownHostException unavailable) { }
            try {
                InetAddress peer = LocalBonjourName.resolve(link, name);
                if (peer != null && current.add(peer)) {
                    Host verified = verifyAddress(link, origin, name, port, peer, announced);
                    if (verified != null) return verified;
                }
            } catch (IOException unavailable) { }
            if (current.isEmpty() && hint != null) {
                Host verified = verifyAddress(link, origin, name, port, hint.address, announced);
                if (verified != null) return verified;
            }
        }
        throw new IOException("这台电脑未提供可用的附近手机页面");
    }

    static List<NearbyPhones.Phone> read(Host host) throws IOException, JSONException {
        HttpURLConnection http = BrowserSenderPage.open(host.network, host.origin + "/api/nearby/phones", "GET");
        try {
            if (http.getResponseCode() != 200) throw new IOException("电脑尚未提供附近手机名单");
            try (InputStream in = http.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                RelayApi.copy(in, out, 32 * 1024);
                return parse(host, new JSONObject(out.toString("UTF-8")));
            }
        } finally { http.disconnect(); }
    }

    static List<NearbyPhones.Phone> parse(Host host, JSONObject roster) throws JSONException {
        if (roster.getInt("version") != 1) throw new JSONException("未知的手机名单格式");
        JSONArray rows = roster.getJSONArray("phones");
        List<NearbyPhones.Phone> result = new ArrayList<>();
        for (int index = 0; index < Math.min(64, rows.length()); index++) {
            JSONObject row = rows.optJSONObject(index);
            if (row == null) continue;
            String route = row.optString("path"), id = row.optString("id");
            if (!validRoute(route) || !route.equals(PREFIX + id)) continue;
            String name = NearbyPhones.displayName(row.optString("name"), "");
            if (name.isEmpty()) continue;
            String service = row.optString("service", name);
            int port = row.optInt("port", -1);
            if (port < 1 || port > 65535) continue;
            result.add(new NearbyPhones.Phone(host.origin + route, name, service, port, route, host.address, host.port));
        }
        return result;
    }

    String saved() { return preferences.getString(SAVED, ""); }

    private String linkKey(DirectHost.LanLink current) {
        return bootCount + "/" + current.network.getNetworkHandle() + "/" + current.address.getHostAddress() + "/" + current.prefixLength;
    }

    private Host lastVerified(DirectHost.LanLink current, String origin) {
        if (origin.isEmpty() || !origin.equalsIgnoreCase(saved())) return null;
        if (manual != null && Objects.equals(manual.network, current.network) && current.canReach(manual.address)) return manual;
        if (bootCount < 0 || current.network == null) return null;
        try {
            JSONObject data = new JSONObject(preferences.getString(VERIFIED_PEER, ""));
            if (!origin.equalsIgnoreCase(data.getString("origin")) || !linkKey(current).equals(data.getString("link"))) return null;
            InetAddress ip = InetAddress.getByAddress(Base64.getUrlDecoder().decode(data.getString("ip")));
            if (current.canReach(ip)) return new Host(current.network, ip, URI.create(origin).getPort(), origin + "/nearby/");
        } catch (JSONException | IllegalArgumentException | java.net.UnknownHostException invalid) { }
        return null;
    }

    private void remember(String origin, DirectHost.LanLink current, Host verified) {
        SharedPreferences.Editor editor = preferences.edit().putString(SAVED, origin);
        try {
            if (bootCount >= 0 && current.network != null) {
                JSONObject data = new JSONObject().put("origin", origin).put("link", linkKey(current))
                        .put("ip", Base64.getUrlEncoder().withoutPadding().encodeToString(verified.address.getAddress()));
                editor.putString(VERIFIED_PEER, data.toString());
            } else editor.remove(VERIFIED_PEER);
        } catch (JSONException invalid) { editor.remove(VERIFIED_PEER); }
        editor.apply();
    }

    void save(String input, Consumer<String> done) {
        String origin;
        try { origin = normalize(input); } catch (RuntimeException invalid) { done.accept("请输入同一 Wi-Fi 电脑的拾景网址。"); return; }
        DirectHost.LanLink selected = link;
        if (selected == null) { done.accept("请先连接与电脑相同的 Wi-Fi。"); return; }
        long request = ++saveRequest;
        RelayDiscovery discovery = relays;
        Host hint = lastVerified(selected, origin);
        work.execute(() -> {
            try {
                Host verified = verifySaved(selected, origin, discovery == null ? Collections.emptyList() : discovery.browserRelays(), hint);
                read(verified);
                main.post(() -> {
                    if (saveRequest != request || !NearbyPhones.sameLink(link, selected)) { done.accept("已取消保存。"); return; }
                    remember(origin, selected, verified);
                    restart();
                    manual = verified;
                    manualChecked = SystemClock.elapsedRealtime();
                    changed.run();
                    done.accept(null);
                });
            } catch (Exception unavailable) {
                String note = URI.create(origin).getHost().toLowerCase(java.util.Locale.ROOT).contains(".local")
                        ? "未能确认这个电脑名称对应的拾景服务。请检查 Wi-Fi 和端口，或输入电脑的局域网 IP。"
                        : "无法验证电脑上的拾景服务，请检查网址、Wi-Fi 和中继版本。";
                main.post(() -> done.accept(note));
            }
        });
    }

    void forget() {
        saveRequest++;
        preferences.edit().remove(SAVED).remove(VERIFIED_PEER).apply();
        restart();
        changed.run();
    }

    Set<String> pages() {
        Set<String> pages = new LinkedHashSet<>();
        if (manual != null) pages.add(manual.page);
        if (link != null && relays != null) {
            List<String> announced = new ArrayList<>();
            for (Host host : relays.browserRelays()) {
                if (Objects.equals(link.network, host.network) && link.canReach(host.address)) announced.add(host.page);
            }
            announced.sort(java.util.Comparator.comparing((String page) -> !page.toLowerCase(java.util.Locale.ROOT).contains(".local:"))
                    .thenComparing(String.CASE_INSENSITIVE_ORDER));
            pages.addAll(announced);
        }
        return pages;
    }

    List<NearbyPhones.Phone> phones() { return new ArrayList<>(phones.values()); }
    boolean current(NearbyPhones.Phone peer) { return phones.get(peer.key) == peer; }

    private void poll() {
        long round = generation;
        DirectHost.LanLink selected = link;
        if (selected == null) return;
        List<Host> announced = relays == null ? Collections.emptyList() : relays.browserRelays();
        String saved = saved();
        Host cached = manual;
        Host hint = lastVerified(selected, saved);
        long checked = manualChecked;
        work.execute(() -> {
            Host remembered = cached;
            long verifiedAt = checked;
            if (!saved.isEmpty() && (checked == 0 || SystemClock.elapsedRealtime() - checked > 20_000)) {
                verifiedAt = SystemClock.elapsedRealtime();
                try { remembered = verifySaved(selected, saved, announced, hint); } catch (Exception unavailable) { remembered = null; }
            }
            Map<String, Host> sources = new LinkedHashMap<>();
            if (remembered != null) sources.put(remembered.origin, remembered);
            for (Host host : announced) {
                if (Objects.equals(selected.network, host.network) && selected.canReach(host.address)) sources.put(host.origin, host);
            }
            Map<String, NearbyPhones.Phone> fresh = new LinkedHashMap<>();
            boolean readRemembered = false;
            for (Host host : sources.values()) {
                try {
                    for (NearbyPhones.Phone phone : read(host)) fresh.put(phone.key, phone);
                    if (remembered != null && remembered.origin.equals(host.origin)) readRemembered = true;
                }
                catch (Exception unavailable) { }
            }
            Host verified = remembered;
            boolean recordPeer = readRemembered && verifiedAt != checked;
            long timestamp = verifiedAt;
            main.post(() -> {
                if (generation != round) return;
                String oldPage = manual == null ? null : manual.page;
                manual = verified;
                manualChecked = timestamp;
                if (recordPeer) remember(saved, selected, verified);
                for (Map.Entry<String, NearbyPhones.Phone> entry : fresh.entrySet()) {
                    NearbyPhones.Phone old = phones.get(entry.getKey());
                    if (entry.getValue().sameDirectoryRow(old)) entry.setValue(old);
                }
                boolean updated = !fresh.equals(phones) || !Objects.equals(oldPage, manual == null ? null : manual.page);
                phones = fresh;
                if (updated) changed.run();
                main.postDelayed(poll, 2400);
            });
        });
    }
}
