package io.github.boulea7.photoportal.sender;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.test.InstrumentationTestCase;
import android.view.View;

public final class PhonePhotoFrameInstrumentedTest extends InstrumentationTestCase {
    public void testWhiteLandscapeAndBlackPortraitUseTheSameThreeMarkedCorners() {
        getInstrumentation().runOnMainSync(() -> {
            PhonePhotoFrame frame = new PhonePhotoFrame(getInstrumentation().getTargetContext());
            frame.setMarked(true);
            int width = 640, height = 800;
            int x1 = frame.getPaddingLeft(), x2 = width - frame.getPaddingRight();
            int y1 = frame.getPaddingTop(), y2 = height - frame.getPaddingBottom();
            int radius = Math.max(4, Math.round(8 * frame.getResources().getDisplayMetrics().density));
            for (int color : new int[]{Color.WHITE, Color.BLACK}) {
                Bitmap source = Bitmap.createBitmap(color == Color.WHITE ? 600 : 150, color == Color.WHITE ? 180 : 450,
                        Bitmap.Config.ARGB_8888);
                Bitmap screen = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                try {
                    source.eraseColor(color);
                    frame.setImageBitmap(source);
                    frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                    frame.layout(0, 0, width, height);
                    frame.draw(new Canvas(screen));
                    for (int[] corner : new int[][]{{x1, y1}, {x2, y1}, {x2, y2}}) {
                        assertDarkBadgeAndLightNumber(screen, corner[0], corner[1], radius);
                    }
                    assertEquals(color, screen.getPixel(width / 2, height / 2));
                    if (color == Color.WHITE) assertEquals(Color.BLACK, screen.getPixel(width / 2, y1 + radius * 2));
                    assertEquals(color, source.getPixel(0, 0));
                    assertEquals(color, source.getPixel(source.getWidth() - 1, source.getHeight() - 1));
                } finally {
                    frame.setImageDrawable(null);
                    source.recycle();
                    screen.recycle();
                }
            }
        });
    }

    private static void assertDarkBadgeAndLightNumber(Bitmap display, int x, int y, int radius) {
        int dark = 0, light = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dy * dy > radius * radius) continue;
                int value = Color.red(display.getPixel(x + dx, y + dy));
                if (value < 30) dark++;
                if (value > 230) light++;
            }
        }
        assertTrue(dark > radius * radius / 2);
        assertTrue(light > radius);
    }
}
