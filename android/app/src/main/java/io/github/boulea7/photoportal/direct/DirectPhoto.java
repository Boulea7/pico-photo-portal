package io.github.boulea7.photoportal.direct;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Inspect the encoded frame before it can be submitted to a bitmap decoder. */
final class DirectPhoto {
    final byte[] bytes;
    final String id, mime, sha;
    final JSONObject info;

    DirectPhoto(byte[] bytes, String mime) throws DirectHttp.Failure {
        int[] size = switch (mime) {
            case "image/jpeg" -> jpeg(bytes);
            case "image/png" -> png(bytes);
            case "image/webp" -> webp(bytes);
            default -> throw new DirectHttp.Failure(415, "unsupported_image_type");
        };
        if (size == null || size[0] <= 0 || size[1] <= 0) throw new DirectHttp.Failure(415, "invalid_image");
        if (size[0] > 32768 || size[1] > 32768 || (long) size[0] * size[1] > 64_000_000) {
            throw new DirectHttp.Failure(413, "image_too_large");
        }
        this.bytes = bytes;
        this.mime = mime;
        this.id = DirectRoom.token(12);
        sha = sha256(bytes);
        info = DirectHttp.object("id", id, "mime", mime, "bytes", bytes.length, "sha256", sha,
                "width", size[0], "height", size[1]);
    }

    static String sha256(byte[] data) {
        final byte[] hash;
        try { hash = MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        char[] digits = "0123456789abcdef".toCharArray(), result = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            result[2 * i] = digits[(hash[i] & 255) >>> 4];
            result[2 * i + 1] = digits[hash[i] & 15];
        }
        return new String(result);
    }

    private static int be16(byte[] data, int at) {
        return (data[at] & 255) << 8 | (data[at + 1] & 255);
    }

    private static int le16(byte[] data, int at) {
        return (data[at] & 255) | (data[at + 1] & 255) << 8;
    }

    private static long le32(byte[] data, int at) {
        return le16(data, at) | (long) le16(data, at + 2) << 16;
    }

    private static long be32(byte[] data, int at) {
        return (long) be16(data, at) << 16 | be16(data, at + 2);
    }

    private static String tag(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.US_ASCII);
    }

    private static int[] jpeg(byte[] data) {
        if (data.length < 4 || be16(data, 0) != 0xffd8) return null;
        int[] size = null;
        for (int at = 2; at + 4 <= data.length; ) {
            if ((data[at++] & 255) != 255) return null;
            while (at < data.length && (data[at] & 255) == 255) at++;
            if (at + 3 > data.length) return null;
            int marker = data[at++] & 255;
            int length = be16(data, at);
            if (length < 2 || length > data.length - at) return null;
            // Baseline, progressive, and lossless variants use different start-of-frame markers.
            if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                if (length < 8) return null;
                size = new int[]{be16(data, at + 5), be16(data, at + 3)};
            }
            if (marker == 0xda) {
                for (int i = at + length; i + 1 < data.length; i++) {
                    if (data[i] == (byte) 0xff && data[i + 1] == (byte) 0xd9) return size;
                }
                return null;
            }
            at += length;
        }
        return null;
    }

    private static int[] png(byte[] data) {
        if (data.length < 45 || be32(data, 0) != 0x89504e47L || be32(data, 4) != 0x0d0a1a0aL
                || be32(data, 8) != 13 || !tag(data, 12).equals("IHDR")) return null;
        boolean pixels = false;
        for (int at = 8; at + 12 <= data.length; ) {
            long length = be32(data, at);
            if (length > data.length - at - 12) return null;
            String name = tag(data, at + 4);
            if (name.equals("IDAT") && length != 0) pixels = true;
            if (name.equals("IEND") && length == 0 && pixels) {
                return new int[]{(int) Math.min(be32(data, 16), Integer.MAX_VALUE),
                        (int) Math.min(be32(data, 20), Integer.MAX_VALUE)};
            }
            at += 12 + (int) length;
        }
        return null;
    }

    private static int[] webp(byte[] data) {
        if (data.length < 25 || !tag(data, 0).equals("RIFF") || !tag(data, 8).equals("WEBP")) return null;
        long end = le32(data, 4) + 8;
        if (end > data.length) return null;
        int[] canvas = null;
        for (int at = 12; at + 8 <= end; ) {
            String name = tag(data, at);
            long length = le32(data, at + 4);
            int start = at + 8;
            if (length > end - start) return null;
            // Extended WebP can place metadata ahead of the VP8 or VP8L image.
            if (name.equals("VP8X") && length >= 10) {
                canvas = new int[]{1 + (le16(data, start + 4) | (data[start + 6] & 255) << 16),
                        1 + (le16(data, start + 7) | (data[start + 9] & 255) << 16)};
            } else if (name.equals("VP8 ") && length >= 10 && le16(data, start + 3) == 0x019d && data[start + 5] == 0x2a) {
                return canvas != null ? canvas : new int[]{le16(data, start + 6) & 16383, le16(data, start + 8) & 16383};
            } else if (name.equals("VP8L") && length >= 5 && data[start] == 0x2f) {
                long bits = le32(data, start + 1);
                return canvas != null ? canvas : new int[]{1 + (int) (bits & 16383), 1 + (int) ((bits >>> 14) & 16383)};
            }
            at = start + (int) length + ((int) length & 1);
        }
        return null;
    }
}
