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

    private static final class SampleAxis {
        final int[] first, second;
        final double[] fraction;

        SampleAxis(int length, int side, int stride) {
            first = new int[length];
            second = new int[length];
            fraction = new double[length];
            for (int i = 0; i < length; i++) {
                double p = Math.max(0, Math.min(side - 1, (i + .5) * side / length - .5));
                int start = (int) p;
                first[i] = stride * start;
                second[i] = stride * Math.min(side - 1, start + 1);
                fraction[i] = p - start;
            }
        }
    }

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
        float modelMin = Float.POSITIVE_INFINITY, modelMax = Float.NEGATIVE_INFINITY;
        for (float value : model.inverse) {
            if (!Float.isFinite(value)) throw new IOException("invalid_scene");
            modelMin = Math.min(modelMin, value);
            modelMax = Math.max(modelMax, value);
        }
        // RGB can locate a depth boundary only when the model already separates the layers.
        double layerGap = .04 * ((double) modelMax - modelMin);
        boolean[] bends = depthBends(model.inverse, model.side, .2 * layerGap);
        SampleAxis xs = new SampleAxis(cols, model.side, 1);
        SampleAxis ys = new SampleAxis(rows, model.side, model.side);
        float[] depth = new float[colors.length], visible = new float[count];
        int n = 0;
        for (int y = 0, i = 0; y < rows; y++) {
            job.check();
            for (int x = 0; x < cols; x++, i++) {
                if ((colors[i] >>> 24) == 0) continue;
                depth[i] = sampleInverse(model, ys.first[y] + xs.first[x], ys.first[y] + xs.second[x],
                        ys.second[y] + xs.first[x], ys.second[y] + xs.second[x],
                        xs.fraction[x], ys.fraction[y], colors[i], layerGap, bends);
                visible[n++] = depth[i];
            }
        }
        Arrays.sort(visible);
        double low = percentile(visible, .005), high = percentile(visible, .995);
        double inverseSpan = high - low < Math.max(1e-5, Math.abs(high) * 1e-4) ? 0 : 1 / (high - low);
        for (int i = 0; i < depth.length; i++) {
            // Leave transparent neighbors at zero so the tangent stays on the visible surface.
            if ((colors[i] >>> 24) != 0) depth[i] = distance(depth[i], low, inverseSpan);
        }

        ByteBuffer records = ByteBuffer.allocate(count * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        double du = (double) camera.width / cols, dv = (double) camera.height / rows;
        double[] rayX = new double[cols];
        for (int x = 0; x < cols; x++) rayX[x] = ((x + .5) * du - .5 - camera.cx) / camera.focal;
        for (int y = 0, i = 0; y < rows; y++) {
            job.check();
            double ry = ((y + .5) * dv - .5 - camera.cy) / camera.focal;
            for (int x = 0; x < cols; x++, i++) {
                int rgba = colors[i];
                if ((rgba >>> 24) == 0) continue;
                float z = depth[i];
                double rx = rayX[x];
                float px = (float) (rx * z), py = (float) (ry * z);
                records.putFloat(px).putFloat(py).putFloat(z);
                min[0] = Math.min(min[0], px); max[0] = Math.max(max[0], px);
                min[1] = Math.min(min[1], py); max[1] = Math.max(max[1], py);
                min[2] = Math.min(min[2], z);  max[2] = Math.max(max[2], z);
                double dx = z * du / camera.focal, dy = z * dv / camera.focal;
                double left = z - depth[x == 0 ? i : i - 1], right = depth[x == cols - 1 ? i : i + 1] - z;
                double up = z - depth[y == 0 ? i : i - cols], down = depth[y == rows - 1 ? i : i + cols] - z;
                double jump = .045 * z;
                double dzx = slope(left, right, jump, dx), dzy = slope(up, down, jump, dy);
                // Limit coverage across a silhouette while retaining overlap along it.
                double sx = Math.max(Math.abs(left), Math.abs(right)) > jump ? .77 : 1;
                double sy = Math.max(Math.abs(up), Math.abs(down)) > jump ? .77 : 1;
                writeFootprint(records, sx * (dx + rx * dzx), sx * ry * dzx, sx * dzx,
                        sy * rx * dzy, sy * (dy + ry * dzy), sy * dzy, rgba);
            }
        }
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
                .put("depth", new JSONObject().put("p05", distancePercentile(visible, .05, low, inverseSpan))
                        .put("p50", distancePercentile(visible, .50, low, inverseSpan))
                        .put("p95", distancePercentile(visible, .95, low, inverseSpan)))
                .put("provenance", provenance).put("limits", limits);
        job.check();
        return new DeviceDepth.Scene(metadata, records.array());
    }

    private static double percentile(float[] ordered, double quantile) {
        double index = quantile * (ordered.length - 1);
        int floor = (int) index;
        return ordered[floor] + (index - floor) * (ordered[Math.min(floor + 1, ordered.length - 1)] - ordered[floor]);
    }

    private static float distance(float inverse, double low, double inverseSpan) {
        if (inverseSpan == 0) return 3f;
        double normalized = Math.max(0, Math.min(1, (inverse - low) * inverseSpan));
        return (float) (1 / (1.0 / FAR + normalized * (1.0 / NEAR - 1.0 / FAR)));
    }

    private static double distancePercentile(float[] sortedInverse, double quantile, double low, double inverseSpan) {
        // The depth mapping reverses the order. Interpolate the two mapped samples just as a depth sort would.
        double index = quantile * (sortedInverse.length - 1);
        int i = sortedInverse.length - 1 - (int) index;
        float a = distance(sortedInverse[i], low, inverseSpan);
        float b = distance(sortedInverse[Math.max(0, i - 1)], low, inverseSpan);
        return a + (index - (int) index) * (b - a);
    }

    private static JSONArray vector(float[] values) throws JSONException {
        return new JSONArray().put(values[0]).put(values[1]).put(values[2]);
    }

    private static boolean[] depthBends(float[] inverse, int side, double weakGap) {
        boolean[] bends = new boolean[inverse.length];
        for (int y = 0, i = 0; y < side; y++) {
            for (int x = 0; x < side; x++, i++) {
                // A bend also identifies a small step. A linear depth ramp has zero curvature.
                double center = 2.0 * inverse[i];
                bends[i] = (x > 0 && x + 1 < side && Math.abs(center - inverse[i - 1] - inverse[i + 1]) > weakGap)
                        || (y > 0 && y + 1 < side && Math.abs(center - inverse[i - side] - inverse[i + side]) > weakGap);
            }
        }
        return bends;
    }

    private static float sampleInverse(MidasDepth.Prediction model, int a, int b, int c, int d,
                                       double wx, double wy, int color, double layerGap, boolean[] bends) {
        float za = model.inverse[a], zb = model.inverse[b], zc = model.inverse[c], zd = model.inverse[d];
        if (za == zb && za == zc && za == zd) return za;
        double span = (double) Math.max(Math.max(za, zb), Math.max(zc, zd)) - Math.min(Math.min(za, zb), Math.min(zc, zd));
        if (span <= .2 * layerGap || (span <= layerGap && !(bends[a] || bends[b] || bends[c] || bends[d]))) {
            double top = za + wx * ((double) zb - za), bottom = zc + wx * ((double) zd - zc);
            return (float) (top + wy * (bottom - top));
        }
        double wa = (1 - wx) * (1 - wy) * affinity(color, model.guide[a]);
        double wb = wx * (1 - wy) * affinity(color, model.guide[b]);
        double wc = (1 - wx) * wy * affinity(color, model.guide[c]);
        double wd = wx * wy * affinity(color, model.guide[d]);
        return (float) ((wa * za + wb * zb + wc * zc + wd * zd) / (wa + wb + wc + wd));
    }

    private static double affinity(int a, int b) {
        int r = ((a >> 16) & 255) - ((b >> 16) & 255);
        int g = ((a >> 8) & 255) - ((b >> 8) & 255);
        int blue = (a & 255) - (b & 255);
        // A squared Cauchy weight suppresses the opposite layer without cutting off every donor.
        double scale = 1 + (r * r + g * g + blue * blue) / 2400.0;
        return 1 / (scale * scale);
    }

    private static double slope(double left, double right, double jump, double footprint) {
        // Take a one-sided derivative at occlusions. On a smooth surface minmod suppresses overshoot.
        double slope;
        if (Math.abs(left) > jump) slope = Math.abs(right) > jump ? 0 : right;
        else if (Math.abs(right) > jump) slope = left;
        else slope = left * right <= 0 ? 0 : Math.copySign(Math.min(Math.abs(left), Math.abs(right)), left);
        return Math.max(-2.8 * footprint, Math.min(2.8 * footprint, slope));
    }

    private static void writeFootprint(ByteBuffer out, double ux, double uy, double uz,
                                       double vx, double vy, double vz, int color) {
        if (uz == 0 && vz == 0) {
            // Front-facing tangents are already the two image axes. A quarter-turn puts the longer axis first.
            boolean horizontal = ux >= vy;
            putSizeAndColor(out, Math.max(ux, vy), Math.min(ux, vy), color);
            out.putInt(horizontal ? 0x808080ff : 0xdb8080db);  // little-endian WXYZ bytes
            return;
        }
        // Eigenvectors of the 2x2 tangent Gram matrix give the singular vectors of the lifted pixel.
        double uu = ux * ux + uy * uy + uz * uz, vv = vx * vx + vy * vy + vz * vz;
        double uv = ux * vx + uy * vy + uz * vz;
        double cs, sn;
        if (uv == 0) {
            cs = uu >= vv ? 1 : 0;
            sn = uu >= vv ? 0 : 1;
        } else {
            // Solve around the larger eigenvector component to avoid cancellation at nearly aligned tangents.
            double delta = uu - vv;
            double dominant = .5 * (Math.abs(delta) + Math.sqrt(delta * delta + 4 * uv * uv));
            double ratio = uv / dominant;
            double norm = 1 / Math.sqrt(1 + ratio * ratio);
            cs = delta >= 0 ? norm : Math.abs(ratio) * norm;
            sn = delta >= 0 ? ratio * norm : Math.copySign(norm, uv);
        }
        double ax = cs * ux + sn * vx, ay = cs * uy + sn * vy, az = cs * uz + sn * vz;
        double bx = -sn * ux + cs * vx, by = -sn * uy + cs * vy, bz = -sn * uz + cs * vz;
        double major = Math.sqrt(ax * ax + ay * ay + az * az), minor = Math.sqrt(bx * bx + by * by + bz * bz);
        putSizeAndColor(out, major, minor, color);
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

    private static void putSizeAndColor(ByteBuffer out, double major, double minor, int color) {
        out.putFloat((float) (.78 * major)).putFloat((float) (.78 * minor)).putFloat((float) (.15 * minor));
        out.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color).put((byte) (color >>> 24));
    }

    private static byte quaternionByte(double value) {
        return (byte) Math.max(0, Math.min(255, Math.round(128 + 128 * value)));
    }
}
