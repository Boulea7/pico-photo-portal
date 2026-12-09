package io.github.boulea7.photoportal.depth;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.test.InstrumentationTestCase;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@SuppressWarnings("deprecation")
public final class DeviceDepthInstrumentedTest extends InstrumentationTestCase {
    public void testApkRunsDifferentPhotosThroughBundledModel() throws Exception {
        Context app = getInstrumentation().getTargetContext();
        JSONObject first = runPhoto(app, "waterfall.jpg");
        JSONObject second = runPhoto(app, "autumn.jpg");
        assertFalse(first.getString("splatSha256").equals(second.getString("splatSha256")));
        assertTrue(Math.abs(first.getJSONObject("provenance").getDouble("rawInverseDepthP995")
                - second.getJSONObject("provenance").getDouble("rawInverseDepthP995")) > .01);
    }

    public void testOriginalFilePreservesExifInCameraAndFingerprint() throws Exception {
        Context app = getInstrumentation().getTargetContext();
        byte[] original = asset(app, "georgia.jpg");
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, bounds);
        assertTrue(bounds.outWidth != bounds.outHeight);
        File local = File.createTempFile("portal-depth-exif-", ".jpg", app.getCacheDir());
        try {
            Files.write(local.toPath(), original);
            ExifInterface tags = new ExifInterface(local.getPath());
            tags.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_ROTATE_90));
            tags.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "50");
            tags.saveAttributes();
            DeviceDepth.Scene scene = DeviceDepth.reconstruct(app, local, () -> false);
            JSONObject info = checkScene(scene, Files.readAllBytes(local.toPath()));
            JSONObject camera = info.getJSONObject("camera");
            assertEquals(bounds.outHeight, camera.getInt("width"));
            assertEquals(bounds.outWidth, camera.getInt("height"));
            assertEquals(50 * Math.hypot(bounds.outWidth, bounds.outHeight) / Math.hypot(36, 24),
                    camera.getDouble("fx"), 1e-4);
            assertEquals("exif-35mm-equivalent", info.getJSONObject("provenance").getString("cameraIntrinsics"));
        } finally {
            local.delete();
        }
    }

    private static JSONObject runPhoto(Context app, String assetName) throws Exception {
        byte[] source = asset(app, assetName);
        return checkScene(DeviceDepth.reconstruct(app, source, () -> false), source);
    }

    private static JSONObject checkScene(DeviceDepth.Scene scene, byte[] source) throws Exception {
        JSONObject info = new JSONObject(new String(scene.json, StandardCharsets.UTF_8));
        assertEquals(DeviceDepth.hex(DeviceDepth.digest().digest(source)), info.getString("sourceSha256"));
        assertEquals(DeviceDepth.hex(DeviceDepth.digest().digest(scene.splat)), info.getString("splatSha256"));
        JSONObject provenance = info.getJSONObject("provenance");
        assertEquals(MidasDepth.SHA256, provenance.getString("weightsSha256"));
        assertEquals("device", provenance.getString("inferenceLocation"));
        assertTrue(provenance.getString("backend").startsWith("cpu-"));
        assertTrue(provenance.getDouble("rawInverseDepthP995") > provenance.getDouble("rawInverseDepthP005"));
        int count = info.getInt("count");
        assertTrue(count > 1000 && count <= DeviceDepth.MAX_RECORDS);
        assertEquals(count * 32, scene.splat.length);
        JSONObject depth = info.getJSONObject("depth");
        assertTrue(depth.getDouble("p95") > depth.getDouble("p05") + .1);
        ByteBuffer data = ByteBuffer.wrap(scene.splat).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i += 17) {
            int offset = i * 32;
            assertTrue(data.getFloat(offset + 8) > 0);
            assertTrue(data.getFloat(offset + 16) > data.getFloat(offset + 20));
            assertTrue(data.getFloat(offset + 20) > 0);
        }
        return info;
    }

    private static byte[] asset(Context app, String name) throws Exception {
        try (InputStream input = app.getAssets().open(name); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[32 * 1024];
            int n;
            while ((n = input.read(chunk)) != -1) out.write(chunk, 0, n);
            return out.toByteArray();
        }
    }
}
