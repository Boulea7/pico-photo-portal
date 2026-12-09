package io.github.boulea7.photoportal;

import android.graphics.Bitmap;
import android.graphics.Color;

import junit.framework.TestCase;

public final class AlignmentGuideInstrumentedTest extends TestCase {
    private static final int ACTIVE = 0xffffce66, CONFIRMED = 0xff9ae5d5;
    private static final int[] X = {96, 300, 300}, Y = {110, 110, 370};

    public void testFirstCornerAndOpaqueBackdrop() {
        Bitmap first = AlignmentGuide.render("对齐 1/3 · 看向相框，在标记 ① 左上角捏住");
        try {
            assertEquals(1200, first.getWidth());
            assertEquals(480, first.getHeight());
            for (int y = 0; y < first.getHeight(); y += 7) {
                for (int x = 0; x < first.getWidth(); x += 7) assertEquals(255, Color.alpha(first.getPixel(x, y)));
            }
            assertMarks(first, 1, 0);
            assertTrue(Color.luminance(first.getPixel(96, 235)) > 0.85);
            assertTrue(Color.luminance(first.getPixel(88, 235)) < 0.08);
            assertLegibleInstruction(first);
        } finally { first.recycle(); }
    }

    public void testSecondThenThirdCornerAndRelease() {
        String[] messages = {"对齐 2/3 · 已对齐 ①，松开右手", "已对齐 ① · 松开右手，继续标记 ②",
                "对齐 2/3 · 在标记 ② 右上角捏住", "对齐 3/3 · 已对齐 ②，松开右手"};
        for (int i = 0; i < messages.length; i++) {
            Bitmap frame = AlignmentGuide.render(messages[i]);
            try {
                int active = i == 3 ? 3 : 2;
                assertMarks(frame, active, active - 1);
                assertLegibleInstruction(frame);
            } finally { frame.recycle(); }
        }
    }

    public void testHoldProgressFillsTheTrack() {
        Bitmap early = AlignmentGuide.render("对齐 3/3 · 保持捏住 25%");
        Bitmap late = AlignmentGuide.render("对齐 3/3 · 保持捏住 75%");
        try {
            assertMarks(late, 3, 2);
            int shortBar = count(early, ACTIVE, 400, 340, 1110, 361);
            int longBar = count(late, ACTIVE, 400, 340, 1110, 361);
            assertTrue(shortBar > 2000);
            assertTrue(longBar > shortBar * 2.8 && longBar < shortBar * 3.2);
        } finally { early.recycle(); late.recycle(); }
    }

    public void testTrackingLossAndCompletion() {
        String[] states = {"让头显看见张开的右手。", "手机已断开，请重新配对。", "已对齐 · 看向相框，在旁边捏起",
                "已对齐 · 让托手机的左手回到视野中", "对齐 3/3 · 已对齐 ③，松开右手"};
        for (int i = 0; i < states.length; i++) {
            Bitmap frame = AlignmentGuide.render(states[i]);
            try {
                assertMarks(frame, 0, i >= 2 ? 3 : 0);
                assertLegibleInstruction(frame);
            } finally { frame.recycle(); }
        }
    }

    private static void assertMarks(Bitmap frame, int active, int completed) {
        for (int i = 0; i < 3; i++) {
            int x = X[i], y = Y[i];
            assertEquals("Active mark " + (i + 1), i + 1 == active,
                    count(frame, ACTIVE, x - 45, y - 45, x + 46, y + 46) > 500);
            assertEquals("Confirmed mark " + (i + 1), i < completed,
                    count(frame, CONFIRMED, x - 45, y - 45, x + 46, y + 46) > 500);
        }
    }

    private static void assertLegibleInstruction(Bitmap frame) {
        int brightPixels = count(frame, 0xfff6fbfc, 396, 112, 1153, 320);
        assertTrue("The action must occupy readable space beside the diagram", brightPixels > 1300);
    }

    private static int count(Bitmap frame, int color, int left, int top, int right, int bottom) {
        int result = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                if (frame.getPixel(x, y) == color) result++;
            }
        }
        return result;
    }
}
