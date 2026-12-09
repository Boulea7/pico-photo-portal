package io.github.boulea7.photoportal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp

@Composable internal fun WindowPhotoPanel(host: PhotoLibraryHost) {
    val pickup = host.windowPickup
    val image = pickup.preview
    if (image == null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(40.dp)) {
                    val reach = size.minDimension / 2
                    for (color in listOf(Color.Black, Color.White)) {
                        val stroke = if (color == Color.Black) 4.dp.toPx() else 2.dp.toPx()
                        drawCircle(color, reach * .13f, center, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                        for (direction in listOf(Offset(1f, 0f), Offset(-1f, 0f), Offset(0f, 1f), Offset(0f, -1f))) {
                            drawLine(color, center + direction * (reach * .35f), center + direction * reach, stroke)
                        }
                    }
                }
            }
            Label("把窗口移到屏幕旁边。捏合「两秒后取景」，让照片居于头显正前方。", 18)
            Status(pickup.note)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action("两秒后取景", pickup::take, Glyph.Capture, enabled = !pickup.busy, outline = true)
                Action("从手机选图", { host.showPhones(help = true) })
                if (pickup.failed && host.canTryNativeCamera())
                    Action("试用原生空间取景", host::tryNativeCamera)
            }
        }
        return
    }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            val ratio = image.width.toFloat() / image.height
            val width = minOf(maxWidth, maxHeight * ratio)
            val target = if (pickup.pickingCorners) Modifier.pointerInput(image) {
                detectTapGestures { at ->
                    pickup.chooseCorner(Offset((at.x / size.width).coerceIn(0f, 1f), (at.y / size.height).coerceIn(0f, 1f)))
                }
            } else Modifier
            Box(Modifier.size(width, width / ratio).background(Color.Black).then(target)) {
                Image(image.asImageBitmap(), "本次头显取景预览", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                if (pickup.pickingCorners) Canvas(Modifier.fillMaxSize()) {
                    val points = pickup.corners.map { Offset(it.x * size.width, it.y * size.height) }
                    points.zipWithNext().forEach { (start, end) -> drawLine(Color.White, start, end, 2.dp.toPx()) }
                    points.forEach {
                        drawCircle(Color.Black, 5.dp.toPx(), it)
                        drawCircle(Color.White, 3.dp.toPx(), it)
                    }
                }
            }
        }
        Column(Modifier.weight(.85f).fillMaxHeight().panelScroll().padding(vertical = 2.dp)) {
            if (pickup.pickingCorners) {
                val corner = listOf("左上", "右上", "右下", "左下")[pickup.corners.size.coerceIn(0, 3)]
                Label("捏合照片的${corner}角", 20, medium = true)
            } else Label("确认取景", 20, medium = true)
            Status(pickup.note)
            if (!pickup.pickingCorners) {
                Action("使用此照片并进入空间", pickup::confirm, outline = true, enabled = !pickup.busy)
            }
            Action(if (pickup.pickingCorners) "重选四角" else "调整照片四角", pickup::adjustCorners, enabled = !pickup.busy)
            Action("重新取景", pickup::take, enabled = !pickup.busy)
        }
    }
}
