package io.github.boulea7.photoportal.localsend;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** LocalSend v2's "Share via link" download API. Each instance belongs to one selected origin. */
public final class LocalSendClient implements AutoCloseable {
    static final int MAX_IMAGE = 12 * 1024 * 1024;
    private static final int MAX_METADATA = 512 * 1024;
    private static final String API = "/api/localsend/v2/";

    interface Transport { HttpURLConnection open(String path) throws IOException; }

    static final class Peer {
        final String alias, fingerprint;
        final boolean sharing;

        Peer(JSONObject json) throws JSONException, IOException {
            if (!json.getString("version").matches("2[.][0-9]+")) throw new Problem("此设备不支持 LocalSend v2。");
            alias = displayName(json.optString("alias"), "LocalSend");
            fingerprint = identifier(json.getString("fingerprint"));
            sharing = json.optBoolean("download", false);
        }
    }

    public static final class Photo {
        public final String name, mime;
        public final int size;
        final String id, sha;

        private Photo(String id, String name, String mime, int size, String sha) {
            this.id = id;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.sha = sha;
        }
    }

    static final class Session {
        final String id;
        final List<Photo> photos;
        Session(String id, List<Photo> photos) { this.id = id; this.photos = Collections.unmodifiableList(photos); }
    }

    static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    static final class Status extends IOException {
        final int code;
        Status(int code) {
            super(switch (code) {
                case 401 -> "请输入手机 LocalSend 设置的 PIN。";
                case 403 -> "手机已拒绝请求或已停止分享。";
                case 404, 410 -> "这次分享已结束，请重新打开手机的分享链接。";
                case 409 -> "手机正在处理其他请求，请稍后再试。";
                case 429 -> "请求过于频繁，请稍后再试。";
                default -> "LocalSend 请求未成功（HTTP " + code + "）。";
            });
            this.code = code;
        }
    }

    private final Transport transport;
    private HttpURLConnection active;
    private boolean closed;

    LocalSendClient(Transport transport) { this.transport = transport; }

    Peer inspect() throws IOException, JSONException { return new Peer(json("info", false, 3000)); }

    Session prepare(Peer expected, String pin, Session previous) throws IOException, JSONException {
        if (!expected.sharing) throw new Problem("请先在手机 LocalSend 选择照片并开启「通过链接分享」。");
        String path = "prepare-download";
        if (previous != null) path += "?sessionId=" + encode(previous.id);
        if (pin != null && !pin.isEmpty()) path += (previous == null ? "?" : "&") + "pin=" + encode(pin);
        JSONObject result = json(path, true, 90000);
        Peer actual = new Peer(result.getJSONObject("info"));
        if (!expected.fingerprint.equals(actual.fingerprint)) throw new Problem("分享设备已改变，请重新选择。");
        JSONObject files = result.getJSONObject("files");
        List<Photo> photos = new ArrayList<>();
        for (Iterator<String> it = files.keys(); it.hasNext(); ) {
            String key = it.next();
            JSONObject file = files.optJSONObject(key);
            if (file == null || !key.equals(file.optString("id")) || !validId(key)) continue;
            String name = displayName(file.optString("fileName"), "");
            if (name.isEmpty()) continue;
            long size = file.optLong("size", -1);
            String mime = photoType(file.optString("fileType"), name);
            if (mime == null || size <= 0 || size > MAX_IMAGE) continue;
            String sha = file.isNull("sha256") ? "" : file.optString("sha256");
            if (!sha.isEmpty() && !sha.matches("[0-9a-fA-F]{64}")) continue;
            photos.add(new Photo(key, name, mime, (int) size, sha));
        }
        photos.sort(Comparator.comparing((Photo p) -> p.name, String.CASE_INSENSITIVE_ORDER).thenComparing(p -> p.id));
        return new Session(identifier(result.getString("sessionId")), photos);
    }

    byte[] download(Session session, Photo selected) throws IOException {
        if (session == null || !session.photos.contains(selected)) throw new Problem("请从当前分享中选择一张照片。");
        HttpURLConnection http = open("download?sessionId=" + encode(session.id) + "&fileId=" + encode(selected.id), false, 16000);
        try {
            check(http);
            long length = http.getContentLengthLong();
            if (length >= 0 && length != selected.size) throw new Problem("照片大小已改变，请刷新分享列表。");
            byte[] data = new byte[selected.size];
            try (InputStream in = http.getInputStream()) {
                int used = 0;
                while (used < data.length) {
                    int count = in.read(data, used, data.length - used);
                    if (count < 0) throw new Problem("照片传输中断，请重试。");
                    used += count;
                }
                if (in.read() != -1) throw new Problem("照片超过分享中声明的大小。");
            }
            if (!signatureMatches(data, selected.mime)) throw new Problem("这份文件的内容与照片格式不符。");
            if (!selected.sha.isEmpty() && !digestMatches(data, selected.sha)) throw new Problem("照片校验失败，请重新分享。");
            return data;
        } finally { finish(http); }
    }

    private JSONObject json(String path, boolean post, int timeout) throws IOException, JSONException {
        HttpURLConnection http = open(path, post, timeout);
        try {
            if (post) {
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(0);
                http.getOutputStream().close();
            }
            check(http);
            if (http.getContentLengthLong() > MAX_METADATA) throw new Problem("分享清单过大，请在手机上减少所选项目。");
            try (InputStream in = http.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n > MAX_METADATA - out.size()) throw new Problem("分享清单过大，请在手机上减少所选项目。");
                    out.write(buf, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally { finish(http); }
    }

    private synchronized HttpURLConnection open(String path, boolean post, int timeout) throws IOException {
        if (closed) throw new Problem("已取消请求。");
        HttpURLConnection http = transport.open(API + path);
        http.setInstanceFollowRedirects(false);
        http.setUseCaches(false);
        http.setConnectTimeout(3000);
        http.setReadTimeout(timeout);
        http.setRequestMethod(post ? "POST" : "GET");
        http.setRequestProperty("Accept-Encoding", "identity");
        active = http;
        return http;
    }

    private static void check(HttpURLConnection http) throws IOException {
        int status = http.getResponseCode();
        if (status != 200) throw new Status(status);
    }

    private void finish(HttpURLConnection http) {
        synchronized (this) { if (active == http) active = null; }
        http.disconnect();
    }

    @Override public void close() {
        HttpURLConnection http;
        synchronized (this) { closed = true; http = active; }
        if (http != null) http.disconnect();
    }

    private static String encode(String value) throws IOException { return URLEncoder.encode(value, "UTF-8"); }

    private static boolean validId(String value) {
        return !value.isEmpty() && value.length() <= 512 && value.chars().noneMatch(Character::isISOControl);
    }

    private static String identifier(String value) throws IOException {
        if (!validId(value)) throw new Problem("手机返回了无效的分享清单。");
        return value;
    }

    private static String displayName(String value, String fallback) {
        String clean = value.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
        return clean.isEmpty() ? fallback : clean.substring(0, Math.min(128, clean.length()));
    }

    private static String photoType(String type, String name) {
        String mime = type.toLowerCase(Locale.ROOT);
        if (mime.equals("image/jpeg") || mime.equals("image/png") || mime.equals("image/webp")) return mime;
        // Some file providers describe all files as binary. The selected bytes are checked before staging.
        if (!mime.isEmpty() && !mime.equals("application/octet-stream")) return null;
        String file = name.toLowerCase(Locale.ROOT);
        if (file.endsWith(".jpg") || file.endsWith(".jpeg")) return "image/jpeg";
        if (file.endsWith(".png")) return "image/png";
        if (file.endsWith(".webp")) return "image/webp";
        return null;
    }

    private static boolean signatureMatches(byte[] data, String mime) {
        if (data.length < 12) return false;
        return switch (mime) {
            case "image/jpeg" -> data[0] == (byte) 0xff && data[1] == (byte) 0xd8 && data[2] == (byte) 0xff;
            case "image/png" -> data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
                    && data[4] == 13 && data[5] == 10 && data[6] == 26 && data[7] == 10;
            case "image/webp" -> data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                    && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
            default -> false;
        };
    }

    private static boolean digestMatches(byte[] data, String hex) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            byte[] expected = new byte[digest.length];
            for (int i = 0; i < expected.length; i++) expected[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            return MessageDigest.isEqual(digest, expected);
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
