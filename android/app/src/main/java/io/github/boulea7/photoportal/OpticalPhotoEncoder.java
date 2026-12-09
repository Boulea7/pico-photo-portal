package io.github.boulea7.photoportal;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

final class OpticalPhotoEncoder {
    private OpticalPhotoEncoder() {}

    static byte[] jpeg(int width, int height, byte[] rgba) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            int[] row = new int[width];
            for (int y = 0, index = 0; y < height; y++) {
                for (int x = 0; x < width; x++, index += 4) {
                    row[x] = 0xff000000 | (rgba[index] & 255) << 16 | (rgba[index + 1] & 255) << 8 |
                            (rgba[index + 2] & 255);
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, jpeg)) throw new IOException("Unable to encode photo");
            return jpeg.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }
}
