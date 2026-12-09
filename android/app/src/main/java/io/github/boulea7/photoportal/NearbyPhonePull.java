package io.github.boulea7.photoportal;

import android.net.Network;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executor;

/** Reads only the current selection of the phone that approved this in-memory grant. */
final class NearbyPhonePull {
    interface Receiver { JSONObject stage(String mime, byte[] image) throws IOException, JSONException; }

    private final Network network;
    private final String origin, token;
    final boolean singlePhoto;
    private String revision, unacknowledged;
    private HttpURLConnection active;
    private boolean closed;

    NearbyPhonePull(Network network, String origin, String token) {
        this(network, origin, "", token, false);
    }

    NearbyPhonePull(Network network, String origin, String route, String token) {
        this(network, origin, route, token, false);
    }

    NearbyPhonePull(Network network, String origin, String route, String token, boolean singlePhoto) {
        this.network = network;
        if (!route.isEmpty() && !BrowserPhoneDirectory.validRoute(route)) throw new IllegalArgumentException("无效的网页手机路径");
        this.origin = RelayApi.origin(origin) + route;
        this.token = token;
        this.singlePhoto = singlePhoto;
    }

    private synchronized HttpURLConnection open(String path) throws IOException {
        if (closed) throw new IOException("同步已关闭");
        active = connection(path);
        return active;
    }

    private HttpURLConnection connection(String path) throws IOException {
        URL target = new URL(origin + path);
        HttpURLConnection http = (HttpURLConnection) (network == null ? target.openConnection(Proxy.NO_PROXY)
                : network.openConnection(target, Proxy.NO_PROXY));
        http.setInstanceFollowRedirects(false);
        http.setUseCaches(false);
        http.setConnectTimeout(3500);
        http.setReadTimeout(9000);
        http.setRequestProperty("Authorization", "Bearer " + token);
        http.setRequestProperty("Accept-Encoding", "identity");
        return http;
    }

    private void finished(HttpURLConnection http) {
        synchronized (this) { if (http == active) active = null; }
        http.disconnect();
    }

    void close() {
        close(Runnable::run, false);
    }

    void close(Executor cleanup, boolean notifyPhone) {
        HttpURLConnection http;
        synchronized (this) { closed = true; http = active; }
        cleanup.execute(() -> {
            if (http != null) http.disconnect();
            if (notifyPhone) endSharing();
        });
    }

    private void endSharing() {
        HttpURLConnection http = null;
        try {
            http = connection("/v1/disconnect");
            http.setConnectTimeout(1500);
            http.setReadTimeout(2000);
            http.setRequestMethod("POST");
            http.setDoOutput(true);
            http.setFixedLengthStreamingMode(0);
            http.getResponseCode();
        } catch (IOException unavailable) {
            // The handset may already have revoked this foreground grant.
        } finally { if (http != null) http.disconnect(); }
    }

    boolean step(Receiver receiver) throws IOException, JSONException {
        // An ACK may be lost after staging. Retry it first so the same revision is never restaged.
        if (unacknowledged != null) { acknowledge(); return true; }
        HttpURLConnection http = open("/v1/photo");
        try {
            if (revision != null) http.setRequestProperty("If-None-Match", "\"" + revision + "\"");
            int status = http.getResponseCode();
            if (status == 204 || status == 304 && revision != null) return false;
            if (status != 200) throw new RelayApi.StatusException(status);
            String tag = http.getHeaderField("ETag");
            String mime = http.getHeaderField("Content-Type");
            long length = http.getContentLengthLong();
            if (tag == null || !tag.matches("\"[A-Za-z0-9_-]{1,96}\"") || mime == null
                    || length <= 0 || length > RelayApi.PHOTO_LIMIT) throw new IOException("手机返回的照片无效");
            String next = tag.substring(1, tag.length() - 1);
            if (next.equals(revision)) return false;
            mime = mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!(mime.equals("image/jpeg") || mime.equals("image/png") || mime.equals("image/webp"))) throw new IOException("不支持的照片格式");
            byte[] data = new byte[(int) length];
            try (DataInputStream input = new DataInputStream(http.getInputStream())) { input.readFully(data); }
            synchronized (this) { if (closed) return false; }
            JSONObject accepted = receiver.stage(mime, data).getJSONObject("state").getJSONObject("photo");
            RelayApi.id(accepted.getString("id"));
            if (accepted.getInt("bytes") != data.length) {
                throw new IOException("头显未确认收到完整照片");
            }
            revision = next;
            unacknowledged = next;
        } finally { finished(http); }
        acknowledge();
        return true;
    }

    private void acknowledge() throws IOException, JSONException {
        HttpURLConnection http = open("/v1/ack");
        try {
            byte[] body = new JSONObject().put("revision", unacknowledged).toString().getBytes(StandardCharsets.UTF_8);
            http.setRequestMethod("POST");
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", "application/json");
            http.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = http.getOutputStream()) { out.write(body); }
            int status = http.getResponseCode();
            if (status != 204) throw new RelayApi.StatusException(status);
            unacknowledged = null;
        } finally { finished(http); }
    }
}
