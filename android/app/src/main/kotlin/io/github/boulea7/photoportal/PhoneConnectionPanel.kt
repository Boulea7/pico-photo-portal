package io.github.boulea7.photoportal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable internal fun NearbyHome(host: PhotoLibraryHost, state: PanelState, inlinePhoto: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Label("从手机发送原图", 20, medium = true, modifier = Modifier.weight(1f).padding(start = 5.dp).semantics { heading() })
        Action("连接手机", { host.showPhones() }, Glyph.Phone, outline = true)
    }
    state.connectedPhone?.let { Status("已连接 · $it") }
    if (state.pending) {
        Status("等待${state.pendingPhone?.let { "「$it」" } ?: "手机"}允许连接。")
        MenuRow("取消请求", host.app::cancelPhoneRequest)
        return
    }
    val photo = state.photo
    when {
        photo?.remoteId != null -> {
            if (inlinePhoto) {
                Row(Modifier.fillMaxWidth().padding(bottom = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    PhotoImage(photo, Modifier.size(74.dp, 56.dp).clip(RoundedCornerShape(8.dp)), preview = true)
                    Status("已收到 · ${photo.title}")
                }
            } else Status("已收到 · ${photo.title}")
            PickupPhonePhoto(host)
        }
        state.connectedPhone != null -> Status("在手机上选一张照片，选好后会在这里显示。")
        state.phones.isEmpty() && state.browserPages.isNotEmpty() -> {
            Label("用手机浏览器打开", 15, Muted, modifier = Modifier.padding(start = 6.dp, top = 12.dp, bottom = 2.dp))
            Label(state.browserPages.first(), 16, medium = true, modifier = Modifier.padding(horizontal = 6.dp))
        }
        state.phones.isEmpty() -> Status("尚未发现可连接的手机。")
    }
    if (state.phones.any { it.key != state.connectedKey }) {
        Label(if (state.connectedPhone == null) "选择手机" else "切换手机", 15, Muted,
            modifier = Modifier.padding(start = 6.dp, top = 7.dp).semantics { heading() })
        DeviceRows(host, state)
    }
    if (state.phones.isEmpty() && state.connectedPhone == null) {
        MenuRow("手机没出现？", { host.showPhones(help = true) }, trailing = Glyph.Next)
    }
}

@Composable private fun PickupPhonePhoto(host: PhotoLibraryHost) {
    Action("对齐并拾取", { host.enter(align = true) }, Glyph.Space, Modifier.fillMaxWidth(), enabled = !host.entering, outline = true)
}

@Composable internal fun PhoneConnectionPanel(host: PhotoLibraryHost, state: PanelState, modifier: Modifier) {
    var directPage by rememberSaveable { mutableStateOf(false) }
    val otherPhones = state.phones.any { it.key != state.connectedKey }
    Column(modifier.padding(horizontal = 4.dp, vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (host.error.isNotBlank()) Status(host.error)
        if (host.cameraSettingsNeeded) Action("打开相机权限设置", host::cameraSettings, outline = true)
        when {
            state.pending -> {
                SectionTitle("等待手机允许连接")
                Status("在${state.pendingPhone?.let { "「$it」" } ?: "手机"}上允许本次连接。")
                state.connectedPhone?.let { Status("仍连接 · $it") }
                MenuRow("取消请求", host.app::cancelPhoneRequest)
            }
            state.connectedPhone != null || state.photo?.remoteId != null -> {
                SectionTitle(state.connectedPhone?.let { "已连接 · $it" } ?: "已收到手机照片")
                val photo = state.photo
                if (photo?.remoteId != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PhotoImage(photo, Modifier.size(78.dp, 64.dp).clip(RoundedCornerShape(9.dp)), preview = true)
                        Label(photo.title, 17, medium = true, lines = 2, modifier = Modifier.weight(1f))
                    }
                    PickupPhonePhoto(host)
                } else {
                    Status("在手机上选择一张照片，选好后会在这里显示。")
                }
            }
            else -> {
                SectionTitle("用手机浏览器打开拾景")
                if (state.browserPages.isEmpty()) {
                    Status("尚未发现同一 Wi-Fi 的拾景网页。")
                    if (state.phones.isEmpty()) {
                        MenuRow("使用头显网页", {
                            directPage = !directPage
                            if (directPage && !state.direct && !state.connecting) host.app.connect("", true)
                        }, trailing = if (directPage) Glyph.Down else Glyph.Next)
                    }
                } else {
                    state.browserPages.forEach { url -> Label(url, 19, medium = true, modifier = Modifier.padding(horizontal = 6.dp)) }
                    Status("保持网页打开，在下方点手机名称。")
                }
            }
        }
        if (directPage) {
            val room = state.session
            if (state.direct && room != null) {
                Label(room.origin + "/phone/", 19, medium = true, modifier = Modifier.padding(horizontal = 6.dp))
                Label("配对码 ${room.pairCode}", 17, modifier = Modifier.padding(horizontal = 6.dp))
                Status("在手机浏览器输入这个地址，用配对码连接后选照片。")
            } else if (state.connecting) Status("正在打开头显网页…")
            else MenuRow("重新打开头显网页", { host.app.connect("", true) }, trailing = Glyph.Next)
        }
        connectionError(state.connectionNote)?.let { Status(it) }
        if (otherPhones) {
            SectionTitle(if (state.connectedPhone == null) "选择手机" else "切换手机")
            DeviceRows(host, state)
        }
        if (!state.pending) {
            MenuRow("手机没出现？", { host.phoneHelp = !host.phoneHelp }, trailing = if (host.phoneHelp) Glyph.Down else Glyph.Next)
            if (host.phoneHelp) {
                Status("手机和头显需连同一 Wi-Fi。手机网页保持打开，若已停止共享可重新开启。")
                MenuRow("重新查找", host::retryDiscovery)
                MenuRow("其他连接方式", { host.show(LibraryPage.Connection) }, Glyph.Connect, trailing = Glyph.Next)
            }
        }
    }
}

private fun connectionError(note: String): String? {
    val failures = listOf("失败", "中断", "未能", "已离开", "拒绝", "超时", "过期", "不可达", "已改变", "正处理其他请求")
    return note.takeIf { text -> failures.any(text::contains) }
}

@Composable private fun SectionTitle(text: String) {
    Label(text, 20, medium = true, modifier = Modifier.padding(start = 6.dp, top = 4.dp).semantics { heading() })
}

@Composable private fun DeviceRows(host: PhotoLibraryHost, state: PanelState) {
    state.phones.filterNot { it.key == state.connectedKey }.forEach { phone ->
        key(phone.key) {
            val sameName = state.phones.filter { it.key != phone.key && it.name == phone.name }
            Spacer(Modifier.height(5.dp))
            Target(action = { host.askPhone(phone) }, modifier = Modifier.fillMaxWidth(), outline = true,
                enabled = !state.connecting && !state.pending) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Mark(Glyph.Phone)
                    Column(Modifier.weight(1f)) {
                        Label(phone.name, 17, medium = true, lines = 2)
                        if (sameName.isNotEmpty()) {
                            val address = phone.address.hostAddress.orEmpty()
                            val detail = if (sameName.any { it.address == phone.address }) {
                                val hostAddress = if (':' in address) "[$address]" else address
                                "$hostAddress:${phone.servicePort}"
                            } else address
                            Label(detail, 14, Muted)
                        }
                    }
                    Mark(Glyph.Next, 16, Muted)
                }
            }
        }
    }
}
