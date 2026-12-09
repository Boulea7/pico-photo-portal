package io.github.boulea7.photoportal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class WindowPhotoPickup(
    private val activity: ComponentActivity,
    private val allowed: () -> Boolean,
    private val enter: () -> Unit,
) {
    private val camera = lazy { SpatialWindowCamera(activity.applicationContext) }
    private var job: Job? = null
    private var version = 0
    var preview by mutableStateOf<Bitmap?>(null)
        private set
    var original by mutableStateOf<Bitmap?>(null)
        private set
    var pickingCorners by mutableStateOf(false)
        private set
    var corners by mutableStateOf(emptyList<Offset>())
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var note by mutableStateOf("")
        private set

    fun clear(keepCamera: Boolean = false) {
        version++
        job?.cancel()
        job = null
        busy = false
        failed = false
        note = ""
        original = null
        preview = null
        pickingCorners = false
        corners = emptyList()
        if (!keepCamera && camera.isInitialized()) camera.value.release()
    }

    fun take() {
        if (busy) return
        clear(keepCamera = true)
        if (!allowed()) { note = "请回到头显窗口，并在系统设置中允许拾景使用相机。"; return }
        busy = true
        note = "正在连接头显取景服务…"
        val shot = version
        job = activity.lifecycleScope.launch {
            var stage = "连接头显取景服务"
            try {
                val image = camera.value.takePhoto(
                    checkAccess = { withContext(Dispatchers.Main.immediate) {
                        if (shot != version || !allowed()) throw SecurityException()
                    } },
                    ready = { withContext(Dispatchers.Main.immediate) { note = "两秒后取景。请把头转向照片，保持正对。" } },
                    stage = { stage = it },
                )
                if (shot == version && allowed()) {
                    original = image
                    preview = image
                    note = "请核对取样范围。可调整照片四角，去掉边框和周围画面。"
                }
            } catch (_: TimeoutCancellationException) {
                if (shot == version) { failed = true; note = "${stage}超时。请重试，或从手机选图。" }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: SecurityException) { if (shot == version) note = "取景已中止。请检查头显窗口和相机授权。" }
            catch (missing: LinkageError) { if (shot == version) unavailable("此系统缺少窗口取景服务", missing) }
            catch (cause: Exception) { if (shot == version) unavailable("${stage}失败", cause) }
            finally { if (shot == version) busy = false }
        }
    }

    private fun unavailable(reason: String, cause: Throwable) {
        failed = true
        Log.i("PhotoPortal", "SpatialML: $reason (${cause.javaClass.simpleName})")
        note = "${reason}。可重新取景，或从手机选图。"
    }

    fun adjustCorners() {
        if (busy || original == null) return
        preview = original
        corners = emptyList()
        pickingCorners = true
        note = ""
    }

    fun chooseCorner(point: Offset) {
        val source = original ?: return
        if (!pickingCorners || busy) return
        corners = corners + point
        if (corners.size == 4) {
            val crop = rectifyWindowPhoto(source, corners)
            if (crop == null) {
                corners = emptyList()
                note = "四角需要围住同一张照片，请从左上角重新选。"
            } else {
                preview = crop
                pickingCorners = false
                note = "请核对裁好的照片。确认后会在头显上保存并重建。"
            }
        }
    }

    fun confirm() {
        val crop = preview ?: return
        if (busy || pickingCorners) return
        if (!allowed()) { clear(); note = "取景已中止。请检查相机授权后重新取景。"; return }
        val shot = version
        busy = true
        note = "正在保存确认的照片…"
        job = activity.lifecycleScope.launch {
            try {
                val jpeg = withContext(Dispatchers.Default) {
                    ByteArrayOutputStream().use { bytes ->
                        check(crop.compress(Bitmap.CompressFormat.JPEG, 95, bytes))
                        bytes.toByteArray()
                    }
                }
                if (shot != version || !allowed()) { clear(); return@launch }
                (activity.application as PortalApp).importWindowCrop(jpeg) { failure ->
                    if (shot == version) {
                        busy = false
                        if (failure == null) {
                            clear()
                            if (allowed()) enter()
                        } else note = failure
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (shot == version) { busy = false; note = "裁片未能保存。请重新确认或取景。" }
            }
        }
    }
}

internal fun rectifyWindowPhoto(source: Bitmap, corners: List<Offset>): Bitmap? {
    if (corners.size != 4 || corners.any { it.x !in 0f..1f || it.y !in 0f..1f }) return null
    val points = corners.map { Offset(it.x * source.width, it.y * source.height) }
    // All four turns must be clockwise in image space. Reject crossed or almost collinear selections.
    for (index in 0..3) {
        val first = points[(index + 1) % 4] - points[index]
        val second = points[(index + 2) % 4] - points[(index + 1) % 4]
        if (first.x * second.y - first.y * second.x < 32f) return null
    }
    fun edge(a: Int, b: Int) = hypot(points[a].x - points[b].x, points[a].y - points[b].y)
    val width = ((edge(0, 1) + edge(3, 2)) / 2).roundToInt()
    val height = ((edge(0, 3) + edge(1, 2)) / 2).roundToInt()
    if (width < 48 || height < 48) return null
    val transform = Matrix()
    val input = FloatArray(8) { if (it % 2 == 0) points[it / 2].x else points[it / 2].y }
    val destination = floatArrayOf(0f, 0f, width.toFloat(), 0f, width.toFloat(), height.toFloat(), 0f, height.toFloat())
    if (!transform.setPolyToPoly(input, 0, destination, 0, 4)) return null
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawBitmap(source, transform, Paint(Paint.FILTER_BITMAP_FLAG))
    }
}
