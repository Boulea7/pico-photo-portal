package io.github.boulea7.photoportal.depth;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class GaussianEdgeTest {
    private static final int WIDTH = 400, HEIGHT = 300, SIDE = 256;
    private static final GaussianSurface.Camera CAMERA = new GaussianSurface.Camera(WIDTH, HEIGHT, 0);
    private final int[] pixels = new int[WIDTH * HEIGHT];
    private final MidasDepth.Prediction model;
    private final boolean shallow;

    public GaussianEdgeTest() { this(false); }

    private GaussianEdgeTest(boolean shallow) {
        this.shallow = shallow;
        int[] guide = new int[SIDE * SIDE];
        float[] inverse = new float[guide.length];
        for (int y = 0; y < SIDE; y++) {
            for (int x = 0; x < SIDE; x++) {
                double u = (x + .5) * WIDTH / SIDE;
                boolean near = foreground(u, (y + .5) * HEIGHT / SIDE);
                guide[y * SIDE + x] = color(near);
                inverse[y * SIDE + x] = inverse(u, near);
            }
        }
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) pixels[y * WIDTH + x] = color(foreground(x + .5, y + .5));
        }
        model = new MidasDepth.Prediction(inverse, guide, SIDE, "two-layer-fixture");
    }

    private static int color(boolean near) { return near ? 0xffb4775b : 0xff556d96; }

    private static boolean foreground(double x, double y) {
        // Four-pixel-wide oblique pickets against a distant plane, sampled separately on each grid.
        return (x + .19 * y) % 31 < 4;
    }

    private float inverse(double u, boolean near) {
        if (!shallow) return near ? 1 : 0;
        // End planes set the global depth range; the small central step still has an observed color contour.
        if (u <= WIDTH * .18) return 0;
        if (u >= WIDTH * .82) return 1;
        return near ? .535f : .5f;
    }

    private DeviceDepth.Scene build() throws Exception {
        return GaussianSurface.build(CAMERA, pixels, WIDTH, HEIGHT, model, "fixture",
                new DeviceDepth.Job(() -> false));
    }

    private double parallaxError(DeviceDepth.Scene scene) {
        ByteBuffer records = ByteBuffer.wrap(scene.splat).order(ByteOrder.LITTLE_ENDIAN);
        double sum = 0;
        int count = 0;
        for (int y = 1; y < HEIGHT - 1; y++) {
            for (int x = 1; x < WIDTH - 1; x++) {
                if (shallow && (x < WIDTH * .25 || x > WIDTH * .75)) continue;
                int i = y * WIDTH + x, color = pixels[i];
                if (color == pixels[i-1] && color == pixels[i+1]
                        && color == pixels[i-WIDTH] && color == pixels[i+WIDTH]) continue;
                double predicted = records.getFloat(i * 32 + 8);
                double expectedInverse = 1. / 7 + inverse(x + .5, foreground(x + .5, y + .5)) * (1. / 1.25 - 1. / 7);
                // A parallel camera translated by .05 relative scene units shifts u by fx * .05 / z.
                sum += CAMERA.focal * .05 * Math.abs(1 / predicted - expectedInverse);
                count++;
            }
        }
        return sum / count;
    }

    @Test public void fineSilhouettesStayOnTheirLayerDuringCameraTranslation() throws Exception {
        DeviceDepth.Scene scene = build();
        assertEquals(WIDTH * HEIGHT * 32, scene.splat.length);
        assertTrue(parallaxError(scene) < .6);
    }

    @Test public void aSmallDepthStepStillFollowsItsObservedSilhouette() throws Exception {
        GaussianEdgeTest test = new GaussianEdgeTest(true);
        assertTrue(test.parallaxError(test.build()) < .015);
    }

    /** Run this fixture against either version of GaussianSurface on the same warmed host JVM. */
    public static void main(String[] args) throws Exception {
        GaussianEdgeTest test = new GaussianEdgeTest();
        for (int i = 0; i < 30; i++) test.build();
        long[] durations = new long[51];
        DeviceDepth.Scene scene = null;
        for (int i = 0; i < durations.length; i++) {
            long start = System.nanoTime();
            scene = test.build();
            durations[i] = System.nanoTime() - start;
        }
        Arrays.sort(durations);
        GaussianEdgeTest shallow = new GaussianEdgeTest(true);
        System.out.printf(Locale.ROOT, "count=%d edge_mae_px=%.5f median_ms=%.3f shallow_edge_mae_px=%.5f%n",
                scene.splat.length / 32, test.parallaxError(scene),
                durations[durations.length / 2] / (double) TimeUnit.MILLISECONDS.toNanos(1),
                shallow.parallaxError(shallow.build()));
    }
}
