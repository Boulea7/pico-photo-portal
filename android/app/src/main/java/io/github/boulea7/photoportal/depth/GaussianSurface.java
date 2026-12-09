package io.github.boulea7.photoportal.depth;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** A surface Gaussian's two tangent axes follow the local depth Jacobian in camera space. */
final class GaussianSurface {
    private static final float NEAR = 1.25f, FAR = 7f;
    private static final int STRIDE = 32;

    static final class Camera {
        final int width, height;
        final double focal, cx, cy;
        final String focalSource;

        Camera(int width, int height, int equivalentMm) {
            this.width = width;
            this.height = height;
            cx = (width - 1) * .5;
            cy = (height - 1) * .5;
            if (equivalentMm >= 4 && equivalentMm <= 4000) {
                focal = equivalentMm * Math.hypot(width, height) / Math.hypot(36, 24);
                focalSource = "exif-35mm-equivalent";
            } else {
                focal = Math.max(width, height) / (2 * Math.tan(Math.toRadians(32)));
                focalSource = "assumed-64-degree-long-axis";
            }
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("width", width).put("height", height)
                    .put("fx", focal).put("fy", focal).put("cx", cx).put("cy", cy);
        }
    }

    static DeviceDepth.Scene build(Camera camera, int[] colors, int cols, int rows,
                                   MidasDepth.Prediction model, String sourceHash, DeviceDepth.Job job)
            throws IOException, JSONException {
        int count = 0;
        for (int pixel : colors) if ((pixel >>> 24) != 0) count++;
        if (count == 0) throw new IOException("invalid_image");
        for (float value : model.inverse) if (!Float.isFinite(value)) throw new IOException("invalid_scene");
        float[] depth = new float[colors.length], visible = new float[count];
        int n = 0;
        for (int y = 0, i = 0; y < rows; y++) {
            job.check();
            double v = (y + .5) * model.side / rows - .5;
            for (int x = 0; x < cols; x++, i++) {
                double u = (x + .5) * model.side / cols - .5;
                depth[i] = sampleInverse(model, u, v, colors[i]);
                if ((colors[i] >>> 24) != 0) visible[n++] = depth[i];
            }
        }
        Arrays.sort(visible);
        double low = percentile(visible, .005), high = percentile(visible, .995);
        boolean flat = high - low < Math.max(1e-5, Math.abs(high) * 1e-4);
        for (int i = 0; i < depth.length; i++) {
            double normalized = flat ? 0 : Math.max(0, Math.min(1, (depth[i] - low) / (high - low)));
            depth[i] = flat ? 3f : (float) (1 / (1.0 / FAR + normalized * (1.0 / NEAR - 1.0 / FAR)));
        }

        ByteBuffer records = ByteBuffer.allocate(count * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        double du = (double) camera.width / cols, dv = (double) camera.height / rows;
        n = 0;
        for (int y = 0, i = 0; y < rows; y++) {
            job.check();
            double ry = ((y + .5) * dv - .5 - camera.cy) / camera.focal;
            for (int x = 0; x < cols; x++, i++) {
                int rgba = colors[i];
                if ((rgba >>> 24) == 0) continue;
                float z = depth[i];
                double rx = ((x + .5) * du - .5 - camera.cx) / camera.focal;
                float px = (float) (rx * z), py = (float) (ry * z);
                records.putFloat(px).putFloat(py).putFloat(z);
                visible[n++] = z;
                min[0] = Math.min(min[0], px); max[0] = Math.max(max[0], px);
                min[1] = Math.min(min[1], py); max[1] = Math.max(max[1], py);
                min[2] = Math.min(min[2], z);  max[2] = Math.max(max[2], z);
                double dx = z * du / camera.focal, dy = z * dv / camera.focal;
                double dzx = slope(z, depth[x == 0 ? i : i - 1],
                        depth[x == cols - 1 ? i : i + 1], dx);
                double dzy = slope(z, depth[y == 0 ? i : i - cols],
                        depth[y == rows - 1 ? i : i + cols], dy);
                writeFootprint(records, dx + rx * dzx, ry * dzx, dzx,
                        rx * dzy, dy + ry * dzy, dzy, rgba);
            }
        }
        Arrays.sort(visible);
        JSONObject provenance = new JSONObject().put("model", "litert-community/MiDaS-small")
                .put("revision", MidasDepth.REVISION).put("license", "MIT")
                .put("weightsSha256", MidasDepth.SHA256).put("runtime", "LiteRT 1.4.2")
                .put("backend", model.backend).put("inferenceLocation", "device")
                .put("method", "monocular inverse depth and image-surface covariance")
                .put("cameraIntrinsics", camera.focalSource).put("inputShape", new JSONArray().put(256).put(256))
                .put("grid", new JSONArray().put(cols).put(rows)).put("observedCount", count)
                .put("backgroundSupportCount", 0).put("rawInverseDepthP005", low).put("rawInverseDepthP995", high);
        JSONObject limits = new JSONObject().put("scale", "Single-view relative depth with unknown absolute scale.")
                .put("visibility", "Only the visible surfaces of the original photo are observed.");
        JSONObject metadata = new JSONObject().put("version", 1).put("format", "splat32").put("stride", STRIDE)
                .put("count", count).put("sourceCount", cols * rows).put("sourceSha256", sourceHash)
                .put("splatSha256", DeviceDepth.hex(DeviceDepth.digest().digest(records.array())))
                .put("engine", DeviceDepth.ENGINE).put("coordinateSystem", "opencv")
                .put("units", "relative").put("colorSpace", "sRGB").put("camera", camera.toJson())
                .put("bounds", new JSONObject().put("min", vector(min)).put("max", vector(max)))
                .put("depth", new JSONObject().put("p05", percentile(visible, .05))
                        .put("p50", percentile(visible, .50)).put("p95", percentile(visible, .95)))
                .put("provenance", provenance).put("limits", limits);
        job.check();
        return new DeviceDepth.Scene(metadata, records.array());
    }

    private static double percentile(float[] ordered, double quantile) {
        double index = quantile * (ordered.length - 1);
        int floor = (int) index;
        return ordered[floor] + (index - floor) * (ordered[Math.min(floor + 1, ordered.length - 1)] - ordered[floor]);
    }

    private static JSONArray vector(float[] values) throws JSONException {
        return new JSONArray().put(values[0]).put(values[1]).put(values[2]);
    }

    private static float sampleInverse(MidasDepth.Prediction model, double u, double v, int color) {
        int side = model.side;
        u = Math.max(0, Math.min(side - 1, u));
        v = Math.max(0, Math.min(side - 1, v));
        int x = (int) u, y = (int) v;
        int a = y * side + x, b = y * side + Math.min(side - 1, x + 1);
        int c = Math.min(side - 1, y + 1) * side + x, d = c + b - a;
        double wx = u - x, wy = v - y;
        // Upsample with the RGB actually seen by MiDaS, preserving edges in a higher-resolution photo.
        double wa = (1 - wx) * (1 - wy) * affinity(color, model.guide[a]);
        double wb = wx * (1 - wy) * affinity(color, model.guide[b]);
        double wc = (1 - wx) * wy * affinity(color, model.guide[c]);
        double wd = wx * wy * affinity(color, model.guide[d]);
        return (float) ((wa * model.inverse[a] + wb * model.inverse[b]
                + wc * model.inverse[c] + wd * model.inverse[d]) / (wa + wb + wc + wd));
    }

    private static double affinity(int a, int b) {
        int r = ((a >> 16) & 255) - ((b >> 16) & 255);
        int g = ((a >> 8) & 255) - ((b >> 8) & 255);
        int blue = (a & 255) - (b & 255);
        return 1 / (1 + (r * r + g * g + blue * blue) / 2400.0);
    }

    private static double slope(double z, double before, double after, double footprint) {
        double left = z - before, right = after - z, jump = .045 * z;
        // Take a one-sided derivative at occlusions. On a smooth surface minmod suppresses overshoot.
        double slope;
        if (Math.abs(left) > jump) slope = Math.abs(right) > jump ? 0 : right;
        else if (Math.abs(right) > jump) slope = left;
        else slope = left * right <= 0 ? 0 : Math.copySign(Math.min(Math.abs(left), Math.abs(right)), left);
        return Math.max(-2.8 * footprint, Math.min(2.8 * footprint, slope));
    }

    private static void writeFootprint(ByteBuffer out, double ux, double uy, double uz,
                                       double vx, double vy, double vz, int color) {
        // Eigenvectors of the 2x2 tangent Gram matrix give the singular vectors of the lifted pixel.
        double uu = ux * ux + uy * uy + uz * uz, vv = vx * vx + vy * vy + vz * vz;
        double uv = ux * vx + uy * vy + uz * vz;
        double angle = .5 * Math.atan2(2 * uv, uu - vv);
        double cs = Math.cos(angle), sn = Math.sin(angle);
        double ax = cs * ux + sn * vx, ay = cs * uy + sn * vy, az = cs * uz + sn * vz;
        double bx = -sn * ux + cs * vx, by = -sn * uy + cs * vy, bz = -sn * uz + cs * vz;
        double major = Math.sqrt(ax * ax + ay * ay + az * az), minor = Math.sqrt(bx * bx + by * by + bz * bz);
        out.putFloat((float) (.78 * major)).putFloat((float) (.78 * minor)).putFloat((float) (.15 * minor));
        out.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color).put((byte) (color >>> 24));
        ax /= major; ay /= major; az /= major;
        bx /= minor; by /= minor; bz /= minor;
        double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        // Extract around the largest component to keep grazing-angle rotations numerically stable.
        double w = 1 + ax + by + nz, x = 1 + ax - by - nz;
        double y = 1 - ax + by - nz, z = 1 - ax - by + nz;
        if (w >= x && w >= y && w >= z) {
            x = bz - ny; y = nx - az; z = ay - bx;
        } else if (x >= y && x >= z) {
            w = bz - ny; y = bx + ay; z = nx + az;
        } else if (y >= z) {
            w = nx - az; x = bx + ay; z = ny + bz;
        } else {
            w = ay - bx; x = nx + az; y = ny + bz;
        }
        double signOverNorm = Math.copySign(1 / Math.sqrt(w * w + x * x + y * y + z * z), w);
        out.put(quaternionByte(w * signOverNorm)).put(quaternionByte(x * signOverNorm))
                .put(quaternionByte(y * signOverNorm)).put(quaternionByte(z * signOverNorm));
    }

    private static byte quaternionByte(double value) {
        return (byte) Math.max(0, Math.min(255, Math.round(128 + 128 * value)));
    }
}
