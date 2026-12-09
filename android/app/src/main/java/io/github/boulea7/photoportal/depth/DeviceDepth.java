package io.github.boulea7.photoportal.depth;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.media.ExifInterface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Offline reconstruction shared by the LAN photo receiver and the headset's photo picker. */
public final class DeviceDepth {
    public static final String ENGINE = "midas-v2.1-small-litert";
    static final int MAX_RECORDS = 120_000;
    static final int MAX_GRID_SIDE = 1024;
    private static final int MAX_PHOTO_BYTES = 12 * 1024 * 1024;
    private static final Semaphore WORKER = new Semaphore(1, true);

    private DeviceDepth() {}

    public static final class Scene {
        public final String engine = ENGINE;
        public final byte[] json;
        public final byte[] splat;

        Scene(JSONObject metadata, byte[] records) {
            json = metadata.toString().getBytes(StandardCharsets.UTF_8);
            splat = records;
        }
    }

    static final class Job {
        private final BooleanSupplier cancelled;
        private final Thread worker = Thread.currentThread();
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);

        Job(BooleanSupplier cancelled) {
            this.cancelled = cancelled;
        }

        boolean stopped() {
            return worker.isInterrupted() || cancelled.getAsBoolean() || System.nanoTime() - deadline >= 0;
        }

        void check() throws IOException {
            if (worker.isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedIOException("cancelled");
            if (System.nanoTime() - deadline >= 0) throw new IOException("generation_timeout");
        }
    }

    public static Scene reconstruct(Context context, byte[] encodedPhoto, BooleanSupplier cancelled) throws IOException {
        if (encodedPhoto == null || encodedPhoto.length == 0 || encodedPhoto.length > MAX_PHOTO_BYTES) {
            throw new IOException("invalid_image");
        }
        return reconstruct(context, ByteBuffer.wrap(encodedPhoto), new ByteArrayInputStream(encodedPhoto), cancelled);
    }

    /** Reads the photo picker's private copy with its EXIF, color profile, and alpha intact. */
    public static Scene reconstruct(Context context, File originalPhoto, BooleanSupplier cancelled) throws IOException {
        try (FileInputStream input = new FileInputStream(originalPhoto)) {
            FileChannel file = input.getChannel();
            long size = file.size();
            if (size < 1 || size > 32L * 1024 * 1024) throw new IOException("invalid_image");
            return reconstruct(context, file.map(FileChannel.MapMode.READ_ONLY, 0, size), input, cancelled);
        }
    }

    private static Scene reconstruct(Context context, ByteBuffer photo, InputStream exif,
                                     BooleanSupplier cancelled) throws IOException {
        Job job = new Job(cancelled);
        job.check();
        try {
            // Both entry points may be active. Only one interpreter and its native tensor arena may run.
            while (!WORKER.tryAcquire(150, TimeUnit.MILLISECONDS)) job.check();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("cancelled");
        }
        try {
            job.check();
            return build(context, photo, exif, job);
        } finally {
            WORKER.release();
        }
    }

    private static Scene build(Context context, ByteBuffer photo, InputStream exif, Job job) throws IOException {
        int[] sourceSize = new int[2];
        ImageDecoder.Source image = ImageDecoder.createSource(photo.duplicate());
        Bitmap bitmap;
        try {
            // ImageDecoder applies EXIF orientation. Intrinsics and sampling both use the displayed axes.
            bitmap = ImageDecoder.decodeBitmap(image, (decoder, info, source) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                if (w < 1 || h < 1 || Math.max(w, h) > 32768 || (long) w * h > 64_000_000) {
                    throw new IllegalArgumentException("image_too_large");
                }
                sourceSize[0] = w;
                sourceSize[1] = h;
                double ratio = Math.min(1.0, (double) MAX_GRID_SIDE / Math.max(w, h));
                decoder.setTargetSize(Math.max(1, (int) Math.round(w * ratio)),
                        Math.max(1, (int) Math.round(h * ratio)));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            });
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid_image", e);
        }
        try {
            job.check();
            MidasDepth.Prediction prediction = MidasDepth.infer(context.getAssets(), bitmap, job);
            job.check();
            int w = sourceSize[0], h = sourceSize[1];
            double ratio = Math.min(1.0, Math.sqrt((double) MAX_RECORDS / ((long) w * h)));
            ratio = Math.min(ratio, (double) MAX_GRID_SIDE / Math.max(w, h));
            int cols = Math.max(1, (int) (w * ratio)), rows = Math.max(1, (int) (h * ratio));
            int[] colors = readPixels(bitmap, cols, rows);
            GaussianSurface.Camera camera = new GaussianSurface.Camera(w, h, equivalentFocalLength(exif));
            MessageDigest digest = digest();
            digest.update(photo.asReadOnlyBuffer());
            return GaussianSurface.build(camera, colors, cols, rows, prediction, hex(digest.digest()), job);
        } catch (JSONException e) {
            throw new IOException("invalid_scene", e);
        } finally {
            bitmap.recycle();
        }
    }

    static int[] readPixels(Bitmap photo, int width, int height) {
        Bitmap sample = Bitmap.createScaledBitmap(photo, width, height, true);
        try {
            int[] pixels = new int[width * height];
            sample.getPixels(pixels, 0, width, 0, 0, width, height);
            return pixels;
        } finally {
            if (sample != photo) sample.recycle();
        }
    }

    private static int equivalentFocalLength(InputStream input) {
        try {
            ExifInterface exif = new ExifInterface(input);
            return exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0);
        } catch (IOException | IllegalArgumentException ignored) {
            // Photos normalized by senders commonly omit camera metadata.
            return 0;
        }
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value & 255) >>> 4, 16));
            text.append(Character.forDigit(value & 15, 16));
        }
        return text.toString();
    }
}
