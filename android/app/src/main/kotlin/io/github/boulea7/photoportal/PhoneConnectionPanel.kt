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
        state.phones.isEmpty() -> Status("手机无需安装应用。选「连接手机」，用手机浏览器打开拾景。")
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
    val otherPhones = state.phones.any { it.key != state.connectedKey }
    val empty = !otherPhones && !state.pending && state.connectedPhone == null && state.photo?.remoteId == null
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
            empty -> Status("让手机和头显连接同一 Wi-Fi，再用手机浏览器打开拾景。")
        }
        connectionError(state.connectionNote)?.let { Status(it) }
        if (!state.pending && otherPhones) {
            SectionTitle(if (state.connectedPhone == null) "选择手机" else "切换手机")
            DeviceRows(host, state)
        }
        PhoneWebEntry(host, state, empty)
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

@Composable private fun PhoneWebEntry(host: PhotoLibraryHost, state: PanelState, empty: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var directPage by rememberSaveable { mutableStateOf(false) }
    MenuRow("手机上打开拾景网页", { expanded = !expanded }, Glyph.Connect,
        trailing = if (expanded) Glyph.Down else Glyph.Next, outline = empty)
    if (!expanded) return

    val hasRelay = state.browserPages.isNotEmpty()
    if (hasRelay) {
        Status("在手机浏览器输入以下网址，并保持页面打开。")
        state.browserPages.forEach { url -> Label(url, 17, medium = true, modifier = Modifier.padding(horizontal = 8.dp)) }
        Status("在头显选择网页上的手机名称，再到手机上允许连接。")
        MenuRow("使用头显网页", { directPage = !directPage }, trailing = if (directPage) Glyph.Down else Glyph.Next)
    }
    if (!hasRelay || directPage) {
        val room = state.session
        when {
            state.pending -> Status("等待手机确认当前连接。")
            state.direct && room != null -> {
                Status("在手机浏览器打开以下网址，输入配对码，再选照片。")
                Label(room.origin + "/phone/", 17, medium = true, modifier = Modifier.padding(horizontal = 8.dp))
                Label("配对码 ${room.pairCode}", 17, modifier = Modifier.padding(horizontal = 8.dp))
            }
            state.connecting -> Status("正在连接…")
            else -> {
                Status(if (room != null || state.connectedPhone != null) "开启头显网页会切换当前连接。"
                    else "可由头显提供网页，让同一 Wi-Fi 下的手机连接。")
                MenuRow(if (hasRelay) "开启头显直连" else "使用头显网页", { host.app.connect("", true) }, trailing = Glyph.Next)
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
