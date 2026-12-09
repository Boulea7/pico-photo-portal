package io.github.boulea7.photoportal.direct;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Only these phone files and images named by the bundled catalog are public. */
final class DirectAssets {
    static final int PHOTO_LIMIT = 12 * 1024 * 1024;
    static final int SCENE_LIMIT = 16 * 1024 * 1024;
    static final int META_LIMIT = 256 * 1024;
    static final String JSON_TYPE = "application/json; charset=utf-8";

    interface Source { InputStream open(String path) throws IOException; }
    interface Generator { Scene generate(byte[] photo, BooleanSupplier cancelled) throws IOException; }

    static final class Scene {
        final byte[] json, splat;
        final String sample;

        Scene(byte[] json, byte[] splat, String sample) {
            this.json = json;
            this.splat = splat;
            this.sample = sample;
        }

        JSONObject verifiedMetadata(String sha) throws IOException {
            if (json == null || json.length == 0 || json.length > META_LIMIT || splat == null
                    || splat.length == 0 || splat.length > SCENE_LIMIT) throw new IOException("invalid_scene");
            try {
                JSONObject meta = new JSONObject(new String(json, StandardCharsets.UTF_8));
                long count = meta.getLong("count");
                if (!sha.equals(meta.optString("sourceSha256")) || count <= 0
                        || count > SCENE_LIMIT / 32 || count * 32 != splat.length) throw new IOException("invalid_scene");
                if (meta.has("splatSha256") && !DirectPhoto.sha256(splat).equals(meta.optString("splatSha256"))) {
                    throw new IOException("invalid_scene");
                }
                return meta;
            } catch (JSONException invalid) {
                throw new IOException("invalid_scene", invalid);
            }
        }
    }

    private final Source source;
    private final byte[] catalog;
    private final Map<String, String> images = new HashMap<>();
    private final Map<String, String> sampleByHash = new HashMap<>();
    private final Map<String, String> phoneFiles = new HashMap<>();

    DirectAssets(Source source) throws IOException {
        this.source = source;
        catalog = read("catalog.json", 64 * 1024);
        phoneFiles.put("/phone/", "phone/index.html");
        for (String file : new String[]{"index.html", "app.js", "room.js", "photos.js", "gestures.js", "phone.css"}) {
            phoneFiles.put("/phone/" + file, "phone/" + file);
        }
        try {
            JSONArray photos = new JSONObject(new String(catalog, StandardCharsets.UTF_8)).getJSONArray("photos");
            for (int i = 0; i < photos.length(); i++) {
                JSONObject entry = photos.getJSONObject(i);
                String id = entry.getString("id"), url = entry.getString("url"), sha = entry.getString("sha256");
                if (!id.matches("[a-z0-9_-]{1,64}") || !url.equals("/assets/" + id + ".jpg")
                        || !sha.matches("[0-9a-f]{64}")) throw new IOException("invalid_catalog");
                images.put(url, id + ".jpg");
                sampleByHash.put(sha, id);
            }
        } catch (JSONException badCatalog) {
            throw new IOException("invalid_catalog", badCatalog);
        }
    }

    DirectHttp.Reply publicFile(String path) throws IOException {
        if (path.equals("/") || path.equals("/phone")) return DirectHttp.Reply.phoneRedirect();
        if (path.equals("/assets/catalog.json")) return new DirectHttp.Reply(200, JSON_TYPE, catalog);
        String phoneFile = phoneFiles.get(path);
        if (phoneFile != null) {
            String mime = phoneFile.endsWith(".js") ? "text/javascript"
                    : phoneFile.endsWith(".css") ? "text/css" : "text/html";
            return new DirectHttp.Reply(200, mime + "; charset=utf-8", read(phoneFile, 512 * 1024));
        }
        String image = images.get(path);
        if (image != null) return new DirectHttp.Reply(200, "image/jpeg", read(image, PHOTO_LIMIT));
        throw new DirectHttp.Failure(404, "not_found");
    }

    Scene sample(String sha) {
        String id = sampleByHash.get(sha);
        if (id == null) return null;
        String prefix = "scenes/" + id + "/";
        try {
            // An interrupted or mismatched bundle must fall back to inference on the uploaded pixels.
            byte[] meta = read(prefix + "scene.json", META_LIMIT);
            if (!sha.equals(new JSONObject(new String(meta, StandardCharsets.UTF_8)).optString("sourceSha256"))) return null;
            Scene candidate = new Scene(meta, read(prefix + "scene.splat", SCENE_LIMIT), id);
            candidate.verifiedMetadata(sha);
            return candidate;
        } catch (IOException | JSONException incomplete) {
            return null;
        }
    }

    private byte[] read(String asset, int limit) throws IOException {
        try (DataInputStream input = new DataInputStream(source.open(asset))) {
            // APK asset streams report the remaining length. Keep a bounded fallback for other sources.
            int estimate = input.available();
            if (estimate > limit) throw new IOException("asset_too_large");
            byte[] first = new byte[estimate];
            input.readFully(first);
            int next = input.read();
            if (next < 0) return first;
            if (estimate == limit) throw new IOException("asset_too_large");
            ByteArrayOutputStream result = new ByteArrayOutputStream(estimate + 1);
            result.write(first);
            result.write(next);
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (n > limit - result.size()) throw new IOException("asset_too_large");
                result.write(buffer, 0, n);
            }
            return result.toByteArray();
        }
    }
}
