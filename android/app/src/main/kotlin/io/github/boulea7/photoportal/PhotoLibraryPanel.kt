package io.github.boulea7.photoportal

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.Sheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable internal fun PhotoLibraryPanel(host: PhotoLibraryHost, spatial: Boolean) {
    val state = host.state
    val tint = if (spatial) Color(0xAEEFF3F4) else Color(0xFFE8EEF0)
    LaunchedEffect(host, host.entering) {
        withFrameNanos { }
        host.panelVisible()
    }
    CompositionLocalProvider(SpatialPanel provides spatial, UnlockAudio provides { host.app.audio.unlock() }) {
        val phoneSheet = host.page == LibraryPage.Phones
        val connectionSheet = spatial && (phoneSheet || host.page == LibraryPage.Connection || host.page == LibraryPage.LocalSend)
        val page = when {
            !connectionSheet -> host.page
            phoneSheet || host.connectionParent == LibraryPage.Phones -> LibraryPage.Home
            else -> LibraryPage.More
        }
        Box(if (spatial) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            // The PICO container supplies the material and the border facing the room.
            val surface = if (page == LibraryPage.WindowCapture && host.windowPickup.preview == null) Color.Transparent else tint
            Column(Modifier.widthIn(max = 660.dp).fillMaxWidth().heightIn(max = 468.dp).fillMaxHeight()
                .clip(RoundedCornerShape(26.dp)).background(surface).padding(horizontal = 20.dp, vertical = 10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (page != LibraryPage.Home) {
                        Target(action = host::previous, description = "返回") { Mark(Glyph.Back) }
                    }
                    Label(page.title, 25, medium = true, modifier = Modifier.weight(1f).padding(start = 6.dp).semantics { heading() })
                    if (page == LibraryPage.Home) {
                        Action("图库", { host.show(LibraryPage.Gallery) }, Glyph.Gallery)
                        Target(action = { host.show(LibraryPage.More) }, description = "更多") { Mark(Glyph.More) }
                    } else if (page == LibraryPage.Gallery) {
                        Action("导入照片", host::openImage, Glyph.Import)
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (host.error.isNotEmpty() && !connectionSheet && page != LibraryPage.Phones) Status(host.error)
                when (page) {
                    LibraryPage.Home -> {
                        Target(host::pickVisiblePhoto, Modifier.fillMaxWidth(), description = "拾取眼前照片",
                            outline = true, enabled = !host.entering) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Mark(Glyph.Capture, 27)
                                Column(Modifier.weight(1f)) {
                                    Label("拾取眼前照片", 20, medium = true)
                                    Label("在手机相册或显示器上打开照片，看向它并捏合。头显会短暂使用摄像头。", 15, Muted)
                                }
                                Mark(Glyph.Next, 18)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Home(host, state)
                    }
                    LibraryPage.Gallery -> Gallery(host, state)
                    LibraryPage.More -> MoreOptions(host, state)
                    LibraryPage.Phones -> PhoneConnectionPanel(host, state, Modifier.fillMaxSize().panelScroll())
                    LibraryPage.Connection -> ConnectionOptions(host, state, Modifier.fillMaxSize().panelScroll())
                    LibraryPage.LocalSend -> LocalSendPanel(host, Modifier.fillMaxSize().panelScroll())
                    LibraryPage.WindowCapture -> WindowPhotoPanel(host)
                }
            }
        }
        if (connectionSheet) {
            Sheet(onDismissRequest = host::previous, title = { Text(host.page.title) },
                modifier = Modifier.widthIn(max = 520.dp).heightIn(max = 410.dp)) {
                key(host.page) {
                    val body = Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(ControlShape)
                        .background(Color(0xBFEFF3F4)).panelScroll().padding(6.dp)
                    when (host.page) {
                        LibraryPage.Phones -> PhoneConnectionPanel(host, state, body)
                        LibraryPage.LocalSend -> LocalSendPanel(host, body)
                        else -> ConnectionOptions(host, state, body)
                    }
                }
            }
        }
    }
}

@Composable private fun Home(host: PhotoLibraryHost, state: PanelState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 460.dp) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(2f).panelScroll()) {
                    NearbyHome(host, state)
                }
                Box(Modifier.width(1.dp).fillMaxHeight(.9f).background(Hairline))
                Column(Modifier.weight(1f).panelScroll()) {
                    CurrentPhoto(host, state, compact = false)
                    PhotoStatus(host, state)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().panelScroll(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.fillMaxWidth()) { NearbyHome(host, state, inlinePhoto = true) }
                if (state.photo?.remoteId == null) CurrentPhoto(host, state, compact = true)
                PhotoStatus(host, state)
            }
        }
    }
}

@Composable private fun CurrentPhoto(host: PhotoLibraryHost, state: PanelState, compact: Boolean) {
    val photo = state.photo
    if (photo != null) {
        val source = when {
            photo.asset -> "示例照片"
            photo.remoteId != null -> "手机照片"
            else -> "已导入"
        }
        if (compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PhotoImage(photo, Modifier.width(74.dp).height(56.dp).clip(RoundedCornerShape(8.dp)), preview = true)
                Column(Modifier.weight(1f)) {
                    Label(source, 14, Muted)
                    Label(photo.title, 17, medium = true, lines = 2)
                }
                if (photo.remoteId == null) Action("进入空间", { host.enter() }, Glyph.Space, enabled = !host.entering)
            }
        } else {
            Label(source, 15, Muted, modifier = Modifier.padding(start = 2.dp, top = 5.dp, bottom = 6.dp))
            PhotoImage(photo, Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(9.dp)), preview = true)
            Label(photo.title, 17, medium = true, lines = 2, modifier = Modifier.padding(start = 2.dp, top = 6.dp))
            if (photo.remoteId == null) Action("进入空间", { host.enter() }, Glyph.Space, enabled = !host.entering)
        }
    } else if (state.connectedPhone != null) {
        Action("进入空间等待", { host.enter() }, Glyph.Space, enabled = !host.entering)
    } else if (!state.pending) {
        Action("选择照片", { host.show(LibraryPage.Gallery) }, Glyph.Gallery, enabled = !host.entering)
    }
}

@Composable private fun PhotoStatus(host: PhotoLibraryHost, state: PanelState) {
    if (state.sceneNote.startsWith("正在") || listOf("失败", "未完成", "无法", "重试", "未送达").any(state.sceneNote::contains)) {
        Status(state.sceneNote)
    }
    if (state.permissionNote.isNotBlank()) {
        Action("部分空间权限未开启", { host.show(LibraryPage.More) }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable private fun Gallery(host: PhotoLibraryHost, state: PanelState) {
    val scroll = rememberLazyGridState()
    LazyVerticalGrid(GridCells.Adaptive(146.dp), Modifier.fillMaxSize().panelScrollActions(scroll), state = scroll,
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(host.app.catalog, key = { it.id }) { photo ->
            val current = state.photo?.asset == true && state.photo.id == photo.id
            Target(action = { host.select(photo) }, description = "选择${photo.title}" + if (current) "，当前照片" else "") {
                Column(Modifier.fillMaxWidth().padding(5.dp)) {
                    PhotoImage(photo, Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(9.dp)), preview = false)
                    Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 3.dp, top = 6.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Label(photo.title, 16, medium = true, modifier = Modifier.weight(1f), lines = 2)
                        if (current) Mark(Glyph.Check, 16)
                    }
                }
            }
        }
    }
}

@Composable internal fun PhotoImage(photo: PortalPhoto, modifier: Modifier, preview: Boolean) {
    val context = LocalContext.current.applicationContext
    key(photo.asset, photo.image, preview) {
        val bitmap by produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.IO) { try { photo.decode(context, if (preview) 1100 else 360) } catch (_: IOException) { null } }
        }
        val phoneFrame = preview && photo.remoteId != null
        Box(modifier.background(if (phoneFrame) Color.Black else Color(0x181F2D34)).padding(if (phoneFrame) 3.dp else 0.dp),
            contentAlignment = Alignment.Center) {
            bitmap?.let { Image(it.asImageBitmap(), if (preview) photo.title else null, Modifier.fillMaxSize(),
                contentScale = if (preview) ContentScale.Fit else ContentScale.Crop) }
        }
    }
}

@Composable internal fun Status(text: String) {
    if (text.isNotBlank()) Label(text, 15, Muted, modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp)
        .semantics { liveRegion = LiveRegionMode.Polite })
}
