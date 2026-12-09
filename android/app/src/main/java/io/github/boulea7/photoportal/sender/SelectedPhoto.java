package io.github.boulea7.photoportal.sender;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/** An in-memory copy of the single URI granted by the system picker or share sheet. */
public final class SelectedPhoto {
    public final Bitmap preview;
    public final byte[] bytes;
    public final String mime;

    private SelectedPhoto(Bitmap preview, byte[] bytes, String mime) {
        this.preview = preview;
        this.bytes = bytes;
        this.mime = mime;
    }

    public static SelectedPhoto read(Context context, Uri uri) throws IOException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new IOException("需要系统照片");
        ImageDecoder.Source source = ImageDecoder.createSource(context.getContentResolver(), uri);
        Bitmap preview = ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float scale = Math.min(1f, 2048f / Math.max(w, h));
            decoder.setTargetSize(Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
        });
        byte[] original = knownSample(context, uri);
        if (original != null) return new SelectedPhoto(preview, original, "image/jpeg");
        // ImageDecoder applies EXIF rotation. A new JPEG or WebP preserves the visible pixels without the input's GPS tags.
        boolean alpha = preview.hasAlpha();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        Bitmap.CompressFormat format = alpha ? Bitmap.CompressFormat.WEBP : Bitmap.CompressFormat.JPEG;
        if (!preview.compress(format, 90, encoded) || encoded.size() <= 0 || encoded.size() > 12 * 1024 * 1024) {
            preview.recycle();
            throw new IOException("无法转换这张照片");
        }
        return new SelectedPhoto(preview, encoded.toByteArray(), alpha ? "image/webp" : "image/jpeg");
    }

    private static byte[] knownSample(Context context, Uri uri) {
        // Only the exact, bundled public JPEGs use precomputed scenes. All other photos are re-encoded.
        try (InputStream catalog = context.getAssets().open("catalog.json")) {
            byte[] metadata = readAtMost(catalog, 64 * 1024);
            if (metadata == null) return null;
            JSONArray photos = new JSONObject(new String(metadata, java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("photos");
            Set<String> hashes = new HashSet<>();
            int largest = 0;
            for (int i = 0; i < photos.length(); i++) {
                JSONObject entry = photos.getJSONObject(i);
                try (AssetFileDescriptor asset = context.getAssets().openFd(entry.getString("id") + ".jpg")) {
                    largest = (int) Math.max(largest, Math.min(12 * 1024 * 1024L, asset.getLength()));
                }
                hashes.add(entry.getString("sha256"));
            }
            try (InputStream selected = context.getContentResolver().openInputStream(uri)) {
                if (selected == null) return null;
                byte[] data = readAtMost(selected, largest);
                if (data == null) return null;
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
                StringBuilder hash = new StringBuilder();
                for (byte b : digest) hash.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
                return hashes.contains(hash.toString()) ? data : null;
            }
        } catch (Exception unavailable) { return null; }
    }

    private static byte[] readAtMost(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int n;
        while ((n = input.read(buffer)) != -1) {
            if (n > limit - output.size()) return null;
            output.write(buffer, 0, n);
        }
        return output.toByteArray();
    }
}
