package io.github.boulea7.photoportal.depth;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.*;

public class GaussianSurfaceTest {
    private static final String SOURCE = "0123456789abcdef".repeat(4);

    private static DeviceDepth.Job job() {
        return new DeviceDepth.Job(() -> false);
    }

    private static JSONObject metadata(DeviceDepth.Scene scene) throws Exception {
        return new JSONObject(new String(scene.json, StandardCharsets.UTF_8));
    }

    @Test public void varyingInverseDepthProducesOrientedColorSplatsThatReprojectToSource() throws Exception {
        int side = 64, width = 801, height = 603;
        int[] color = new int[side * side];
        float[] inverse = new float[color.length];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                color[y * side + x] = 0xff1944c7;
                inverse[y * side + x] = x + y * .1875f;
            }
        }
        GaussianSurface.Camera camera = new GaussianSurface.Camera(width, height, 35);
        MidasDepth.Prediction estimate = new MidasDepth.Prediction(inverse, color, side, "fixture");
        DeviceDepth.Scene scene = GaussianSurface.build(camera, color, side, side, estimate, SOURCE, job());
        JSONObject info = metadata(scene);
        assertEquals("exif-35mm-equivalent", info.getJSONObject("provenance").getString("cameraIntrinsics"));
        assertEquals("relative", info.getString("units"));
        assertEquals(SOURCE, info.getString("sourceSha256"));
        assertEquals(DeviceDepth.hex(DeviceDepth.digest().digest(scene.splat)), info.getString("splatSha256"));
        assertEquals(color.length * 32, scene.splat.length);
        ByteBuffer data = ByteBuffer.wrap(scene.splat).order(ByteOrder.LITTLE_ENDIAN);
        float[] orderedDepths = new float[color.length];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                int i = (y * side + x) * 32;
                double gx = data.getFloat(i), gy = data.getFloat(i + 4), z = data.getFloat(i + 8);
                orderedDepths[y * side + x] = (float) z;
                assertEquals((x + .5) * width / side - .5, gx * camera.focal / z + camera.cx, 1e-4);
                assertEquals((y + .5) * height / side - .5, gy * camera.focal / z + camera.cy, 1e-4);
                assertTrue(data.getFloat(i + 12) >= .999f * data.getFloat(i + 16));
                assertTrue(data.getFloat(i + 20) > 0 && data.getFloat(i + 20) < data.getFloat(i + 16));
                assertEquals(0x19, data.get(i + 24) & 255);
                assertEquals(0x44, data.get(i + 25) & 255);
                assertEquals(0xc7, data.get(i + 26) & 255);
                assertEquals(255, data.get(i + 27) & 255);
            }
        }
        // The camera-space covariance of a sloping colored surface has nonzero XZ and YZ terms.
        int mid = (42 * side + 42) * 32;
        double[] cov = covariance(data, mid);
        assertTrue(cov[2] < -1e-5);
        assertTrue(cov[4] < -1e-6);
        assertTrue(data.getFloat(8) > 4 * data.getFloat(scene.splat.length - 32 + 8));
        Arrays.sort(orderedDepths);
        JSONObject summary = info.getJSONObject("depth");
        for (int percent : new int[]{5, 50, 95}) {
            double index = percent * (orderedDepths.length - 1) / 100.0;
            int lower = (int) index;
            double expected = orderedDepths[lower] + (index - lower) * (orderedDepths[lower + 1] - orderedDepths[lower]);
            assertEquals(expected, summary.getDouble(percent == 5 ? "p05" : "p" + percent), 1e-6);
        }
    }

    @Test public void tangentFootprintNarrowsOnlyAcrossTheDepthBoundary() throws Exception {
        int side = 32;
        int[] colors = new int[side * side];
        Arrays.fill(colors, 0xff333333);
        float[] inverse = new float[colors.length];
        for (int i = 0; i < inverse.length; i++) inverse[i] = i % side < side / 2 ? 1 : 0;
        GaussianSurface.Camera camera = new GaussianSurface.Camera(side, side, 0);
        MidasDepth.Prediction model = new MidasDepth.Prediction(inverse, colors, side, "fixture");
        DeviceDepth.Scene scene = GaussianSurface.build(camera, colors, side, side, model, SOURCE, job());
        ByteBuffer data = ByteBuffer.wrap(scene.splat).order(ByteOrder.LITTLE_ENDIAN);
        double[] edge = covariance(data, (side + side / 2 - 1) * 32);
        double[] plane = covariance(data, (side + side / 2 - 2) * 32);
        assertEquals(.77, Math.sqrt(edge[0] / plane[0]), .01);
        assertEquals(1., Math.sqrt(edge[3] / plane[3]), .01);
    }

    private static double[] covariance(ByteBuffer data, int start) {
        double[] q = new double[4];
        for (int i = 0; i < q.length; i++) q[i] = (data.get(start + 28 + i) & 255) - 128;
        double norm2 = 0;
        for (double component : q) norm2 += component * component;
        double w = q[0] / Math.sqrt(norm2), x = q[1] / Math.sqrt(norm2);
        double y = q[2] / Math.sqrt(norm2), z = q[3] / Math.sqrt(norm2);
        double[][] r = {
                {1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)},
                {2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)},
                {2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)}
        };
        double[] cov = new double[6];
        for (int i = 0, c = 0; i < 3; i++) {
            for (int j = i; j < 3; j++, c++) {
                for (int k = 0; k < 3; k++) {
                    double sigma = data.getFloat(start + 12 + 4 * k);
                    cov[c] += r[i][k] * r[j][k] * sigma * sigma;
                }
            }
        }
        return cov;
    }

    @Test public void flatDepthAndTransparentPixelsRetainOnlyObservedGeometry() throws Exception {
        GaussianSurface.Camera camera = new GaussianSurface.Camera(257, 1, 0);
        int[] rgb = {0x00ff0000, 0x80123456, 0};
        int[] guide = new int[4];
        float[] inverse = new float[4];
        Arrays.fill(inverse, 8f);
        MidasDepth.Prediction flat = new MidasDepth.Prediction(inverse, guide, 2, "fixture");
        DeviceDepth.Scene scene = GaussianSurface.build(camera, rgb, 3, 1, flat, SOURCE, job());
        JSONObject info = metadata(scene);
        assertEquals(1, info.getInt("count"));
        assertEquals(3, info.getInt("sourceCount"));
        assertEquals("assumed-64-degree-long-axis", info.getJSONObject("provenance").getString("cameraIntrinsics"));
        assertEquals(3, info.getJSONObject("depth").getDouble("p50"), 0);
        assertEquals(128, scene.splat[27] & 255);
        Arrays.fill(rgb, 0);
        assertThrows(IOException.class, () -> GaussianSurface.build(camera, rgb, 3, 1, flat, SOURCE, job()));
    }

    @Test public void invalidModelOutputOrCancellationCannotPublishAScene() {
        GaussianSurface.Camera camera = new GaussianSurface.Camera(1, 1, 0);
        int[] color = {-1};
        float[] inverse = {Float.NaN};
        MidasDepth.Prediction p = new MidasDepth.Prediction(inverse, color, 1, "fixture");
        assertThrows(IOException.class, () -> GaussianSurface.build(camera, color, 1, 1, p, SOURCE, job()));
        inverse[0] = 1;
        assertThrows(InterruptedIOException.class, () -> GaussianSurface.build(camera, color, 1, 1, p,
                SOURCE, new DeviceDepth.Job(() -> true)));
    }
}
