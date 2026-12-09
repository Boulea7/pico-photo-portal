package io.github.boulea7.photoportal;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class PortalPhoto {
    final String id, title, image, geometry;
    final boolean asset;
    final boolean windowCrop;
    final long generation;
    final String remoteId;

    PortalPhoto(String id, String title, String image, String geometry, boolean asset, long generation, String remoteId) {
        this(id, title, image, geometry, asset, generation, remoteId, false);
    }

    PortalPhoto(String id, String title, String image, String geometry, boolean asset, long generation, String remoteId,
                boolean windowCrop) {
        this.id = id;
        this.title = title;
        this.image = image;
        this.geometry = geometry;
        this.asset = asset;
        this.generation = generation;
        this.remoteId = remoteId;
        this.windowCrop = windowCrop;
    }

    PortalPhoto withGeometry(String base) {
        return new PortalPhoto(id, title, image, base, asset, generation, remoteId, windowCrop);
    }

    Bitmap decode(Context context, int maxSide) throws IOException {
        ImageDecoder.Source source = asset ? ImageDecoder.createSource(context.getAssets(), image)
                : ImageDecoder.createSource(new File(image));
        // ImageDecoder applies EXIF orientation before producing the texture used by both eyes.
        return ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float scale = Math.min(1f, (float) maxSide / Math.max(w, h));
            decoder.setTargetSize(Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
        });
    }

    InputStream open(Context context, String path) throws IOException {
        return asset && !new File(path).isAbsolute() ? context.getAssets().open(path) : new FileInputStream(path);
    }

    JSONObject metadata(Context context) throws Exception {
        try (InputStream input = open(context, geometry + "/scene.json")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            RelayApi.copy(input, out, 256 * 1024);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    static byte[] rgba(Bitmap bitmap) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        int[] row = new int[w];
        byte[] bytes = new byte[w * h * 4];
        for (int y = 0, offset = 0; y < h; y++) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1);
            for (int argb : row) {
                bytes[offset++] = (byte) (argb >> 16);
                bytes[offset++] = (byte) (argb >> 8);
                bytes[offset++] = (byte) argb;
                bytes[offset++] = (byte) (argb >>> 24);
            }
        }
        return bytes;
    }
}
