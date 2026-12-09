package io.github.boulea7.photoportal;

import android.net.Network;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Verifies the Mac's public sender page without creating a browser phone or exchanging a room grant. */
final class BrowserSenderPage {
    private static final String PATH = "/nearby/";

    static String verify(Network network, InetAddress peer, int port, byte[] advertisedHost) throws IOException, JSONException {
        return verify(network, peer, port, advertisedHost, null);
    }

    static String verify(Network network, InetAddress peer, int port, byte[] advertisedHost, String expectedName) throws IOException, JSONException {
        String numeric = InetAddress.getByAddress(peer.getAddress()).getHostAddress();
        if (numeric.contains(":")) numeric = "[" + numeric + "]";
        String origin = RelayApi.origin("http://" + numeric + ":" + port);
        if (!available(network, origin, expectedName)) return null;
        String host = localName(advertisedHost);
        if (host != null && network != null) {
            try {
                if (Arrays.asList(network.getAllByName(host)).contains(peer)) return "http://" + host + ":" + port + PATH;
            } catch (IOException unavailable) { }
        }
        return origin + PATH;
    }

    static String localName(byte[] txt) {
        if (txt == null || txt.length > 71) return null;
        String host = new String(txt, StandardCharsets.US_ASCII);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.matches("(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.local") ? host : null;
    }

    private static boolean available(Network network, String origin, String expectedName) throws IOException, JSONException {
        JSONObject health = payload(network, origin + "/api/health", 200);
        if (!"pico-photo-portal".equals(health.optString("service"))) return false;
        if (expectedName != null && !health.isNull("nearbyHost")) {
            String claimed = localName(health.optString("nearbyHost").getBytes(StandardCharsets.US_ASCII));
            if (!expectedName.equalsIgnoreCase(claimed)) return false;
        }
        HttpURLConnection page = open(network, origin + PATH, "HEAD");
        try {
            String type = page.getContentType();
            if (page.getResponseCode() != 200 || type == null || !type.toLowerCase(Locale.ROOT).startsWith("text/html")) return false;
            // New servers can advertise a disabled service explicitly.
            if (health.has("nearby")) return PATH.equals(health.optString("nearby"));
            if ("1".equals(page.getHeaderField("X-Photo-Portal-Nearby"))) return true;
        } finally { page.disconnect(); }

        // An old process may serve the new HTML from disk while its API still returns 404.
        if (!"method_not_allowed".equals(payload(network, origin + "/api/nearby", 405).optString("error"))) return false;
        HttpURLConnection legacy = open(network, origin + PATH, "GET");
        try {
            if (legacy.getResponseCode() != 200) return false;
            try (InputStream in = legacy.getInputStream()) {
                byte[] first = new byte[4096];
                int length = 0, count;
                while (length < first.length && (count = in.read(first, length, first.length - length)) != -1) length += count;
                String html = new String(first, 0, length, StandardCharsets.UTF_8);
                return html.contains("src=\"./nearby.js\"") && html.contains("href=\"./nearby.css\"");
            }
        } finally { legacy.disconnect(); }
    }

    private static JSONObject payload(Network network, String url, int status) throws IOException, JSONException {
        HttpURLConnection http = open(network, url, "GET");
        try {
            if (http.getResponseCode() != status) return new JSONObject();
            try (InputStream in = status >= 400 ? http.getErrorStream() : http.getInputStream()) {
                if (in == null) return new JSONObject();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                RelayApi.copy(in, bytes, 4096);
                return new JSONObject(bytes.toString("UTF-8"));
            }
        } finally { http.disconnect(); }
    }

    static HttpURLConnection open(Network network, String url, String method) throws IOException {
        URL target = new URL(url);
        HttpURLConnection http = (HttpURLConnection) (network == null ? target.openConnection(Proxy.NO_PROXY)
                : network.openConnection(target, Proxy.NO_PROXY));
        http.setRequestMethod(method);
        http.setInstanceFollowRedirects(false);
        http.setUseCaches(false);
        http.setConnectTimeout(1600);
        http.setReadTimeout(2200);
        return http;
    }
}
