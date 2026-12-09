package io.github.boulea7.photoportal;

import android.content.Context;
import android.graphics.Bitmap;

import io.github.boulea7.photoportal.depth.DeviceDepth;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;

/** Private images and offline geometry for the headset picker and a confirmed camera crop. */
final class LocalPhotoScene {
    static PortalPhoto saveCrop(Context context, File dir, byte[] jpeg, long generation) throws IOException {
        return saveCrop(context, dir, jpeg, generation, false);
    }

    static PortalPhoto saveCrop(Context context, File dir, byte[] jpeg, long generation, boolean window) throws IOException {
        if (jpeg == null || jpeg.length < 4 || jpeg.length > RelayApi.PHOTO_LIMIT
                || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216) throw new IOException("无有效的照片裁片");
        Files.createDirectories(dir.toPath());
        File original = new File(dir, "photo.jpg");
        Files.write(original.toPath(), jpeg);
        PortalPhoto crop = new PortalPhoto((window ? "window-" : "optical-") + generation,
                window ? "共享窗口中的照片" : "眼前拾取的照片", original.getPath(), null, false, generation, null, window);
        try {
            Bitmap valid = crop.decode(context, 64);
            valid.recycle();
        } catch (IOException | RuntimeException invalid) {
            Files.deleteIfExists(original.toPath());
            throw invalid;
        }
        return crop;
    }

    static void reconstruct(Context context, PortalPhoto selected, File dir, BooleanSupplier cancelled) throws IOException {
        DeviceDepth.Scene scene;
        if (selected.asset) {
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            try (InputStream in = selected.open(context, selected.image)) { RelayApi.copy(in, encoded, RelayApi.PHOTO_LIMIT); }
            scene = DeviceDepth.reconstruct(context, encoded.toByteArray(), cancelled);
        } else {
            scene = DeviceDepth.reconstruct(context, new File(selected.image), cancelled);
        }
        if (cancelled.getAsBoolean()) throw new IOException("拾取已结束");
        Files.createDirectories(dir.toPath());
        Files.write(new File(dir, "scene.json").toPath(), scene.json);
        Files.write(new File(dir, "scene.splat").toPath(), scene.splat);
    }

    static boolean copySample(Context context, String sample, File dir) throws IOException {
        Files.createDirectories(dir.toPath());
        try {
            for (String file : new String[]{"scene.json", "scene.splat"}) {
                try (InputStream in = context.getAssets().open("scenes/" + RelayApi.id(sample) + "/" + file)) {
                    Files.copy(in, new File(dir, file).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return true;
        } catch (java.io.FileNotFoundException unavailable) { return false; }
    }
}
