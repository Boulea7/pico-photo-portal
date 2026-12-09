package io.github.boulea7.photoportal

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.boulea7.photoportal.localsend.LocalSendImport

@Composable internal fun LocalSendPanel(host: PhotoLibraryHost, modifier: Modifier) {
    var revision by remember { mutableIntStateOf(0) }
    val transfer = remember(host) { LocalSendImport(host.app, host.app::importLocalSendPhoto) { revision++ } }
    DisposableEffect(transfer) {
        transfer.start()
        onDispose { transfer.close() }
    }
    val phase = remember(revision) { transfer.phase() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Status(transfer.note())
        when (phase) {
            LocalSendImport.Phase.DEVICES -> {
                val devices = transfer.devices()
                if (devices.isNotEmpty()) {
                    val scroll = rememberLazyListState()
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 188.dp).panelScrollActions(scroll), state = scroll) {
                        items(devices) { device ->
                            MenuRow(device.name, { transfer.request(device) }, Glyph.Phone,
                                value = if (devices.count { it.name == device.name } > 1) device.address else "", trailing = Glyph.Next)
                        }
                    }
                }
                var manual by rememberSaveable { mutableStateOf(false) }
                MenuRow("输入分享地址", { manual = !manual }, trailing = if (manual) Glyph.Down else Glyph.Next)
                if (manual) {
                    var address by rememberSaveable { mutableStateOf("") }
                    val connect = { if (address.isNotBlank()) transfer.connect(address.trim()) }
                    Column(Modifier.padding(horizontal = 12.dp)) {
                        PanelInput(address, { address = it }, "LocalSend 分享地址", "手机显示的局域网分享地址", connect)
                        Action("连接", connect, Glyph.Connect, enabled = address.isNotBlank())
                    }
                }
                MenuRow("重新查找设备", transfer::backToDevices)
            }
            LocalSendImport.Phase.PIN -> {
                var pin by remember { mutableStateOf("") }
                val submit = {
                    if (pin.isNotBlank()) {
                        transfer.submitPin(pin)
                        pin = ""
                    }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    PanelInput(pin, { pin = it }, "LocalSend PIN", "手机上的 PIN", submit, pin = true)
                    Action("确认", submit, enabled = pin.isNotBlank())
                }
                MenuRow("返回设备", transfer::backToDevices)
            }
            LocalSendImport.Phase.APPROVAL, LocalSendImport.Phase.IMPORTING -> MenuRow("取消", transfer::backToDevices)
            LocalSendImport.Phase.PHOTOS, LocalSendImport.Phase.DONE -> {
                if (phase == LocalSendImport.Phase.DONE) MenuRow("查看照片", { host.show(LibraryPage.Home) }, Glyph.Gallery)
                val photos = transfer.photos()
                if (photos.isNotEmpty()) {
                    val scroll = rememberLazyListState()
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 225.dp).panelScrollActions(scroll), state = scroll) {
                        items(photos) { photo ->
                            MenuRow(photo.name, { transfer.choose(photo) },
                                value = Formatter.formatShortFileSize(host.app, photo.size.toLong()), trailing = Glyph.Next)
                        }
                    }
                }
                MenuRow("刷新照片", transfer::refreshPhotos)
                MenuRow("返回设备", transfer::backToDevices)
            }
        }
    }
}
