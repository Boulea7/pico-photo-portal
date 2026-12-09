package io.github.boulea7.photoportal

import android.content.Context
import android.graphics.Bitmap
import android.os.SharedMemory
import com.pico.spatial.ml.readback.readbackContent
import com.pico.spatial.ml.securemr.GlobalTensor
import com.pico.spatial.ml.securemr.Pipeline
import com.pico.spatial.ml.securemr.SpatialMLInstance
import com.pico.spatial.ml.securemr.SpatialMLSession
import com.pico.spatial.ml.securemr.Tensor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SpatialWindowCamera(private val context: Context) {
    private val client by lazy { SpatialMLInstance.create(context.applicationContext) }
    private data class FramePipeline(val run: Pipeline, val pixels: GlobalTensor, val published: GlobalTensor)
    private var idle: FramePipeline? = null
    private var lifetime = 0

    @Synchronized fun release() {
        lifetime++
        idle = null
    }

    private fun newFramePipeline(): FramePipeline {
        val session = checkNotNull(client.createSession(
            SpatialMLSession.InitInfo(FRAME, FRAME, 0, 0, 0, SpatialMLSession.ContainerType.DISABLED)
        ))
        val output = session.newGlobalTensor(rgb(SIDE))
        val published = session.newGlobalTensor(Tensor.IntArrayInitInfo(1))
        val pipeline = session.newPipeline().apply {
            val left = newLocalTensor(rgb(FRAME))
            rectifiedVSTAccess(null, left, null, null)
            val center = (FRAME - SIDE) / 2 until (FRAME + SIDE) / 2
            copy(left[center, center], output)
            copy(newLocalTensor(1), published)
        }
        return FramePipeline(pipeline, output, published)
    }

    // Only the fixed central square may leave SecureMR. The rest of the camera frame is pipeline-local.
    suspend fun takePhoto(checkAccess: suspend () -> Unit, ready: suspend () -> Unit, stage: (String) -> Unit): Bitmap =
        withContext(Dispatchers.IO) {
            checkAccess()
            val cycle = synchronized(this@SpatialWindowCamera) { lifetime }
            withTimeout(6_000) { while (!client.ready) delay(100) }
            stage("建立相机取景管线")
            // 6.3.4 manages SDK handles with a cleaner. Reuse a completed graph for retakes. Late
            // or cancelled submissions keep their own output and cannot overwrite the next shot.
            val graph = synchronized(this@SpatialWindowCamera) { idle.also { idle = null } } ?: newFramePipeline()
            SharedMemory.create("photo-ready", Int.SIZE_BYTES).use { initial ->
                val memory = initial.mapReadWrite()
                try { memory.order(ByteOrder.nativeOrder()).putInt(0) } finally { SharedMemory.unmap(memory) }
                graph.published.tensorResource = initial
                checkAccess()
                ready()
                delay(2_000)
                checkAccess()
                stage("获取本次相机画面")
                graph.run.submit(emptyMap(), null, null)
                // A submitted task has no public await. Its last assignment publishes this shot.
                withTimeout(4_000) {
                    while (true) {
                        checkAccess()
                        val done = graph.published.readbackContent().use { it.buffer.order(ByteOrder.nativeOrder()).getInt(0) == 1 }
                        if (done) break
                        delay(60)
                    }
                }
                checkAccess()
                stage("读取已授权的彩色取样区")
                val bitmap = graph.pixels.readbackContent().use {
                    stage("验证彩色像素")
                    decodeRgb(it.buffer, SIDE)
                }
                checkAccess()
                synchronized(this@SpatialWindowCamera) { if (cycle == lifetime) idle = graph }
                bitmap
            }
        }

    private fun rgb(side: Int) = Tensor.MultiDimensionalInitInfo(Tensor.DataType.Image.R8G8B8_U, intArrayOf(side, side))

    companion object {
        private const val FRAME = 1024
        private const val SIDE = 768

        internal fun decodeRgb(source: ByteBuffer, side: Int): Bitmap {
            require(side in 2..FRAME)
            val bytes = source.duplicate().apply { rewind() }
            require(bytes.remaining() == side * side * 3) { "Unexpected SpatialML RGB layout" }
            val pixels = IntArray(side * side)
            var lowest = 255
            var highest = 0
            for (index in pixels.indices) {
                val red = bytes.get().toInt() and 255
                val green = bytes.get().toInt() and 255
                val blue = bytes.get().toInt() and 255
                pixels[index] = (255 shl 24) or (red shl 16) or (green shl 8) or blue
                val luma = (red * 77 + green * 150 + blue * 29) ushr 8
                lowest = minOf(lowest, luma)
                highest = maxOf(highest, luma)
            }
            require(highest - lowest >= 8) { "No visible image in SpatialML sample" }
            return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        }
    }
}
