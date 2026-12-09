package io.github.boulea7.photoportal

import android.graphics.Bitmap
import android.graphics.Color
import android.test.InstrumentationTestCase
import androidx.compose.ui.geometry.Offset
import java.nio.ByteBuffer

/** Tests the exact RGB readback and crop boundary without opening a headset camera. */
class WindowPhotoPixelsTest : InstrumentationTestCase() {
    fun testRgbRowOrderAndInvalidBuffers() {
        val bytes = byteArrayOf(-1, 0, 0, 0, -1, 0, 0, 0, -1, -1, -1, -1)
        val picture = SpatialWindowCamera.decodeRgb(ByteBuffer.wrap(bytes), 2)
        assertEquals(Color.RED, picture.getPixel(0, 0))
        assertEquals(Color.GREEN, picture.getPixel(1, 0))
        assertEquals(Color.BLUE, picture.getPixel(0, 1))
        assertEquals(Color.WHITE, picture.getPixel(1, 1))
        for (invalid in listOf(ByteArray(11), ByteArray(13), ByteArray(12))) {
            assertTrue(runCatching { SpatialWindowCamera.decodeRgb(ByteBuffer.wrap(invalid), 2) }.isFailure)
        }
    }

    fun testWarpKeepsOnlyTheChosenRegion() {
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.MAGENTA)
        for (y in 40..218) for (x in 40..218) {
            bitmap.setPixel(x, y, when {
                x < 128 && y < 128 -> Color.RED
                x >= 128 && y < 128 -> Color.GREEN
                x < 128 -> Color.BLUE
                else -> Color.YELLOW
            })
        }
        val corners = listOf(Offset(.20f, .22f), Offset(.80f, .27f), Offset(.76f, .80f), Offset(.24f, .75f))
        val crop = checkNotNull(rectifyWindowPhoto(bitmap, corners))
        assertTrue(crop.width in 135..160 && crop.height in 126..146)
        assertEquals(Color.RED, crop.getPixel(6, 6))
        assertEquals(Color.GREEN, crop.getPixel(crop.width - 7, 6))
        assertEquals(Color.YELLOW, crop.getPixel(crop.width - 7, crop.height - 7))
        assertEquals(Color.BLUE, crop.getPixel(6, crop.height - 7))
        assertNull(rectifyWindowPhoto(bitmap, listOf(corners[0], corners[2], corners[1], corners[3])))
        assertNull(rectifyWindowPhoto(bitmap, List(4) { corners[0] }))
        assertNull(rectifyWindowPhoto(bitmap, corners.drop(1)))
    }
}
