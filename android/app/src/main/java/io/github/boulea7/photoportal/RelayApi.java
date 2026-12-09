package io.github.boulea7.photoportal;

import android.net.Network;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

final class RelayApi {
    static final int PHOTO_LIMIT = 12 * 1024 * 1024;
    static final int SPLAT_LIMIT = 16 * 1024 * 1024;
    private static final int JSON_LIMIT = 512 * 1024;

    static final class StatusException extends IOException {
        final int status;

        StatusException(int status) {
            super("中继返回 HTTP " + status);
            this.status = status;
        }
    }

    static String origin(String value) {
        String text = value.trim();
        if (!text.contains("://")) text = "http://" + text;
        URI uri = URI.create(text);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null || !lanHost(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0
                || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
            throw new IllegalArgumentException("请输入同一局域网的 IP 或 .local 主机名");
        }
        return scheme + "://" + uri.getHost() + ":" + (uri.getPort() < 0 ? 8787 : uri.getPort());
    }

    // Parse only DNS-SD names or IP literals. Never resolve a public name to decide whether it is local.
    private static boolean lanHost(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.equals("localhost") || name.matches("[a-z0-9.-]+[.]local")) return true;
        if (name.startsWith("[") && name.endsWith("]")) {
            String literal = name.substring(1, name.length() - 1).split("%", 2)[0];
            if (!literal.matches("[a-f0-9:]+")) return false;
            try {
                InetAddress address = InetAddress.getByName(literal);
                return address.isLoopbackAddress() || address.isLinkLocalAddress() || (address.getAddress()[0] & 0xfe) == 0xfc;
            } catch (IOException invalid) { return false; }
        }
        String[] parts = name.split("[.]", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) return false;
        }
        int a = octets[0], b = octets[1];
        return a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b >= 16 && b <= 31
                || a == 169 && b == 254 || a == 100 && b >= 64 && b <= 127;
    }

    static String id(String value) {
        if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("无效的照片或会话编号");
        return value;
    }

    static final class Session {
        final String origin, id, viewerToken, phoneToken, pairCode;

        Session(String endpoint, JSONObject object) throws JSONException {
            origin = origin(endpoint);
            id = id(object.getString("id"));
            viewerToken = object.getString("viewerToken");
            phoneToken = object.getString("phoneToken");
            pairCode = object.optString("pairCode");
            if (!viewerToken.matches("[A-Za-z0-9._~-]{8,512}") || !phoneToken.matches("[A-Za-z0-9._~-]{8,512}")) {
                throw new JSONException("缺少有效的配对信息");
            }
        }

        String path(String path) {
            return origin + "/api/sessions/" + id + path;
        }

        String phoneUrl() {
            // The server may advertise an interface other than the one this headset reached.
            return origin + "/phone/#s=" + id + "&t=" + phoneToken;
        }

        JSONObject serialize() throws JSONException {
            return new JSONObject().put("origin", origin).put("id", id).put("viewerToken", viewerToken)
                    .put("phoneToken", phoneToken).put("pairCode", pairCode);
        }
    }

    static Session connect(String endpoint) throws IOException, JSONException {
        String base = origin(endpoint);
        JSONObject health = json("GET", base + "/api/health", null, null);
        if (!"pico-photo-portal".equals(health.optString("service"))) throw new IOException("此地址不是拾景中继");
        return new Session(base, json("POST", base + "/api/sessions", null, null));
    }

    static JSONObject json(String method, String url, String token, JSONObject data) throws IOException, JSONException {
        byte[] bytes = data == null ? null : data.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = open(method, url, token, "application/json", bytes);
        return readJson(connection);
    }

    private static JSONObject readJson(HttpURLConnection connection) throws IOException, JSONException {
        try (InputStream input = checked(connection)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(input, out, JSON_LIMIT);
            return new JSONObject(out.toString("UTF-8"));
        } finally {
            connection.disconnect();
        }
    }

    static void upload(Session session, byte[] jpeg) throws IOException {
        HttpURLConnection connection = uploadRequest(null, session.origin, session.id, session.phoneToken, "image/jpeg", jpeg);
        try (InputStream ignored = checked(connection)) {
            // Existing headset callers receive the committed photo ID through their event poll.
        } finally { connection.disconnect(); }
    }

    static JSONObject upload(String origin, String id, String phoneToken, String mime, byte[] bytes) throws IOException, JSONException {
        return upload(null, origin, id, phoneToken, mime, bytes);
    }

    static JSONObject upload(Network network, String origin, String id, String phoneToken, String mime, byte[] bytes)
            throws IOException, JSONException {
        return readJson(uploadRequest(network, origin, id, phoneToken, mime, bytes));
    }

    private static HttpURLConnection uploadRequest(Network network, String origin, String id, String phoneToken,
                                                   String mime, byte[] bytes) throws IOException {
        if (bytes.length > PHOTO_LIMIT) throw new IOException("照片超过 12 MiB");
        if (!("image/jpeg".equals(mime) || "image/png".equals(mime) || "image/webp".equals(mime))) {
            throw new IOException("不支持的照片格式");
        }
        String path = origin(origin) + "/api/sessions/" + id(id) + "/photo";
        return open(network, "POST", path, phoneToken, mime, bytes);
    }

    static void download(Session session, String path, File target, int limit) throws IOException {
        if (target.isFile()) return;
        HttpURLConnection connection = open("GET", session.path(path), session.viewerToken, null, null);
        File temp = File.createTempFile("download-", ".part", target.getParentFile());
        try (InputStream input = checked(connection); OutputStream output = new FileOutputStream(temp)) {
            if (connection.getContentLengthLong() > limit) throw new IOException("文件超过接收上限");
            if (copy(input, output, limit) == 0) throw new IOException("收到的文件为空");
        } catch (Exception error) {
            temp.delete();
            throw error;
        } finally {
            connection.disconnect();
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            temp.delete();
        }
    }

    private static HttpURLConnection open(String method, String url, String token, String type, byte[] bytes) throws IOException {
        return open(null, method, url, token, type, bytes);
    }

    private static HttpURLConnection open(Network network, String method, String url, String token, String type, byte[] bytes) throws IOException {
        URL endpoint = new URL(url);
        HttpURLConnection connection = (HttpURLConnection) (network == null ? endpoint.openConnection(Proxy.NO_PROXY)
                : network.openConnection(endpoint, Proxy.NO_PROXY));
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(5500);
        connection.setReadTimeout(url.contains("/events?") ? 21000 : 16000);
        connection.setRequestMethod(method);
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        if (bytes != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", type);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            } catch (IOException failure) {
                connection.disconnect();
                throw failure;
            }
        } else if ("POST".equals(method)) {
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(0);
        }
        return connection;
    }

    private static InputStream checked(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        if (code < 200 || code >= 300) throw new StatusException(code);
        return connection.getInputStream();
    }

    static int copy(InputStream input, OutputStream out, int limit) throws IOException {
        byte[] buf = new byte[32 * 1024];
        int total = 0, n;
        while ((n = input.read(buf)) != -1) {
            if (n > limit - total) throw new IOException("文件超过接收上限");
            out.write(buf, 0, n);
            total += n;
        }
        return total;
    }
}
