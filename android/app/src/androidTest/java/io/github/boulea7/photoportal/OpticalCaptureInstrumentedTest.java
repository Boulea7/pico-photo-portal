package io.github.boulea7.photoportal;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Supplies only the post-crop JPEG at the XR boundary; camera acquisition has separate native coverage. */
public final class OpticalCaptureInstrumentedTest extends InstrumentationTestCase {
    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        getInstrumentation().runOnMainSync(task);
        return task.get(3, TimeUnit.SECONDS);
    }

    private static byte[] crop() {
        Bitmap image = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 96; x++) {
            image.setPixel(x, y, 0xff000000 | (x * 2 << 16) | (y * 3 << 8) | (x ^ y));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 93, out));
        image.recycle();
        return out.toByteArray();
    }

    private String deliver(PortalApp app, long attempt, byte[] jpeg) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        ui(() -> { app.importOpticalPhoto(attempt, jpeg, result::complete); return null; });
        return result.get(10, TimeUnit.SECONDS);
    }

    public void testFailureAndSupersededCaptureNeverSubstituteAGalleryPhoto() throws Exception {
        PortalApp app = (PortalApp) getInstrumentation().getTargetContext().getApplicationContext();
        PortalPhoto previous = ui(() -> app.photo);
        long first = ui(app::beginOpticalCapture);
        long second = ui(app::beginOpticalCapture);
        try {
            assertNotNull(deliver(app, first, crop()));
            assertNotNull(deliver(app, second, new byte[]{0, 1, 2, 3}));
            ui(() -> {
                app.failOpticalCapture(second, "相机未提供可读取的画面。");
                assertNull(app.opticalCapture(first));
                assertNull(app.opticalCapture(second).photo);
                assertEquals("相机未提供可读取的画面。", app.opticalCapture(second).note);
                assertSame(previous, app.photo);
                return null;
            });
        } finally { ui(() -> { app.endOpticalCapture(second); return null; }); }
    }

    public void testConfirmedWindowCropStaysPrivateAndInvalidInputPreservesTheCurrentScene() throws Exception {
        PortalApp app = (PortalApp) getInstrumentation().getTargetContext().getApplicationContext();
        PortalPhoto before = ui(() -> app.photo);
        CompletableFuture<String> invalid = new CompletableFuture<>();
        ui(() -> { app.importWindowCrop(new byte[]{1, 2, 3}, invalid::complete); return null; });
        assertNotNull(invalid.get(10, TimeUnit.SECONDS));
        assertSame(before, ui(() -> app.photo));
        byte[] original = crop();
        CompletableFuture<String> imported = new CompletableFuture<>();
        ui(() -> { app.importWindowCrop(original, imported::complete); return null; });
        assertNull(imported.get(10, TimeUnit.SECONDS));
        PortalPhoto saved = ui(() -> app.photo);
        assertTrue(saved.windowCrop);
        assertNull(saved.remoteId);
        assertNull(app.session);
        assertTrue(Arrays.equals(original, Files.readAllBytes(new File(saved.image).toPath())));
        ui(() -> {
            app.localGesture(saved.generation, "lift", .2f, .3f, .05f);
            app.localGesture(saved.generation, "drop", .4f, .6f, 1);
            assertEquals(2, app.phase);
            app.finishHeadsetSession();
            return null;
        });
        app.files.submit(() -> {}).get(75, TimeUnit.SECONDS);
        assertFalse(new File(saved.image).exists());
        assertNull(ui(() -> app.photo));
    }

    public void testDecodedCropUsesPrivateOfflineGeometryAndLocalHandState() throws Exception {
        PortalApp app = (PortalApp) getInstrumentation().getTargetContext().getApplicationContext();
        PortalPhoto gallery = ui(() -> app.photo);
        RelayApi.Session session = app.session;
        long attempt = ui(app::beginOpticalCapture);
        File temp = null;
        try {
            assertNull(ui(() -> app.opticalCapture(attempt).photo));
            byte[] original = crop();
            assertNull(deliver(app, attempt, original));
            PortalPhoto saved = ui(() -> app.opticalCapture(attempt).photo);
            assertTrue(saved.generation > attempt);
            assertNull(saved.remoteId);
            temp = new File(saved.image).getParentFile();
            assertTrue(temp.getCanonicalPath().startsWith(new File(app.getCacheDir(), "optical-captures").getCanonicalPath() + "/"));
            assertTrue(Arrays.equals(original, Files.readAllBytes(new File(saved.image).toPath())));
            ui(() -> {
                int prior = app.phase;
                app.localGesture(saved.generation, "lift", .4f, .6f, .3f);
                assertEquals(1, app.opticalCapture(attempt).phase);
                app.localGesture(saved.generation, "drop", .4f, .6f, 1);
                assertEquals(2, app.opticalCapture(attempt).phase);
                assertEquals(prior, app.phase);
                assertSame(gallery, app.photo);
                assertSame(session, app.session);
                return null;
            });
            long deadline = SystemClock.elapsedRealtime() + 75_000;
            PortalPhoto reconstructed;
            do {
                reconstructed = ui(() -> app.opticalCapture(attempt).photo);
                if (reconstructed.geometry != null || ui(() -> app.opticalCapture(attempt).note.contains("未完成"))) break;
                SystemClock.sleep(100);
            } while (SystemClock.elapsedRealtime() < deadline);
            assertNotNull("The on-device model must reconstruct the actual crop", reconstructed.geometry);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(original);
            StringBuilder sha = new StringBuilder();
            for (byte octet : digest) sha.append(String.format(java.util.Locale.ROOT, "%02x", octet & 255));
            assertEquals(sha.toString(), reconstructed.metadata(app).getString("sourceSha256"));
        } finally {
            ui(() -> { app.endOpticalCapture(attempt); return null; });
            app.files.submit(() -> {}).get(15, TimeUnit.SECONDS);
            if (temp != null) assertFalse(temp.exists());
        }
    }
}
