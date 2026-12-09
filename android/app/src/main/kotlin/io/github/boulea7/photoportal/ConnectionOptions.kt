package io.github.boulea7.photoportal

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TextFieldDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun MoreOptions(host: PhotoLibraryHost, state: PanelState) {
    Column(Modifier.fillMaxSize().panelScroll()) {
        MenuRow("其他连接方式", { host.show(LibraryPage.Connection) }, Glyph.Connect, trailing = Glyph.Next)
        MenuRow("声音", { host.app.setMuted(!state.muted) }, if (state.muted) Glyph.Silent else Glyph.Sound,
            value = if (state.muted) "关" else "开")
        if (state.photo != null || state.connectedPhone != null) {
            MenuRow("对齐手机或显示器", { host.enter(align = true) }, Glyph.Phone, enabled = !host.entering, trailing = Glyph.Next)
        }
        if (state.roomDepthAvailable) {
            MenuRow("房间深度遮挡", host::toggleDepth, value = if (state.roomDepthOn) "开" else "关")
            if (state.roomDepthOn && state.depthNote.isNotBlank()) Status(state.depthNote)
        }
        if (state.permissionNote.isNotBlank()) {
            Status(state.permissionNote)
            MenuRow("系统设置", host::settings, trailing = Glyph.Next)
        }
        if (state.photo != null && state.photo.geometry == null) {
            MenuRow("重新生成空间场景", { host.app.requestReconstruction() }, enabled = !state.sceneNote.contains("正在"))
        }
        if (state.placed && state.photo != null) {
            MenuRow("再次拾取", {
                host.app.photo?.let { host.app.localGesture(it.generation, "replay", .5f, .5f, 0f) }
                host.enter()
            }, Glyph.Space)
        }
    }
}

@Composable internal fun MenuRow(
    label: String, action: () -> Unit, icon: Glyph? = null, value: String = "", trailing: Glyph? = null, enabled: Boolean = true,
    outline: Boolean = false,
) {
    Target(action, Modifier.fillMaxWidth(), enabled = enabled, outline = outline) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (icon != null) Mark(icon)
            Label(label, modifier = Modifier.weight(1f), medium = true, lines = 2)
            if (value.isNotEmpty()) Label(value, 16, Muted)
            if (trailing != null) Mark(trailing, 18, Muted)
        }
    }
}

@Composable internal fun ConnectionOptions(host: PhotoLibraryHost, state: PanelState, modifier: Modifier) {
    var computer by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var pairing by rememberSaveable { mutableStateOf(false) }
    Column(modifier) {
        Status(state.connectionNote)
        if (state.session != null || state.pending) {
            MenuRow(if (state.pending) "取消连接" else "断开连接", { host.app.disconnect() })
        }
        if (state.relays.isNotEmpty()) {
            Label("附近中继", 17, medium = true, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            for (relay in state.relays) {
                MenuRow(relay.removePrefix("http://"), { host.app.connect(relay, false) }, Glyph.Connect,
                    enabled = !state.connecting && !state.pending, trailing = Glyph.Next)
            }
        }
        MenuRow("添加电脑网址", { computer = !computer }, trailing = if (computer) Glyph.Down else Glyph.Next)
        if (computer) ComputerAddress(host)
        MenuRow("输入中继地址", { manual = !manual }, trailing = if (manual) Glyph.Down else Glyph.Next)
        if (manual) RelayAddress(host, state)
        MenuRow("从 LocalSend 导入", { host.show(LibraryPage.LocalSend) }, Glyph.Import, trailing = Glyph.Next)
        Spacer(Modifier.height(2.dp))
        MenuRow("配对码与二维码", { pairing = !pairing }, trailing = if (pairing) Glyph.Down else Glyph.Next)
        if (pairing) {
            val session = state.session
            if (state.pending) Status("等待手机确认连接。")
            else if (session == null) {
                MenuRow("开启头显直连", { host.app.connect("", true) }, enabled = !state.connecting)
            } else PairingCode(session)
        }
    }
}

@Composable private fun ComputerAddress(host: PhotoLibraryHost) {
    val saved = host.app.savedBrowserRelay().orEmpty()
    var address by rememberSaveable { mutableStateOf(saved) }
    var checking by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf("") }
    var invalid by rememberSaveable { mutableStateOf(false) }
    val submit: () -> Unit = {
        if (!checking && address.isNotBlank()) {
            checking = true
            message = ""
            host.app.saveBrowserRelay(address.trim()) { error ->
                checking = false
                invalid = error != null
                message = error ?: "已保存，可返回选择手机。"
                if (error == null) address = host.app.savedBrowserRelay().orEmpty()
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)) {
        Status("输入电脑上的拾景网址，用这台电脑查找手机。")
        PanelInput(address, { address = it; invalid = false; message = "" }, "电脑上的拾景网址", "电脑名.local:端口/nearby/", submit,
            enabled = !checking, invalid = invalid)
        Action(if (checking) "正在验证网址" else "验证并保存", submit, Glyph.Connect, enabled = address.isNotBlank() && !checking)
        if (message.isNotBlank()) Status(message)
        if (saved.isNotBlank()) {
            Status("已添加 · $saved")
            MenuRow("移除电脑网址", {
                host.app.forgetBrowserRelay()
                address = ""; message = "已移除电脑网址。"; invalid = false
            }, enabled = !checking)
        }
    }
}

@Composable private fun RelayAddress(host: PhotoLibraryHost, state: PanelState) {
    var address by rememberSaveable { mutableStateOf(host.app.lastOrigin()) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    val composing = !state.connecting && !state.pending
    val submit: () -> Unit = {
        val origin = try { RelayApi.origin(address) } catch (_: IllegalArgumentException) { null }
        invalid = origin == null
        if (composing && origin != null) host.app.connect(origin, false)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)) {
        PanelInput(address, { address = it; invalid = false }, "中继的 IP、端口或 .local 名称", "192.168.1.10:8787", submit,
            enabled = composing, invalid = invalid)
        if (invalid) Status("请输入同一局域网的 IP 或 .local 主机名，可包含端口。")
        Action("连接中继", submit, Glyph.Connect, enabled = address.isNotBlank() && composing)
    }
}

@Composable internal fun PanelInput(
    value: String, change: (String) -> Unit, label: String, hint: String, submit: () -> Unit,
    enabled: Boolean = true, invalid: Boolean = false, pin: Boolean = false,
) {
    val input = remember { MutableInteractionSource() }
    val focus by input.collectIsFocusedAsState()
    val hover by input.collectIsHoveredAsState()
    val keyboard = KeyboardOptions(keyboardType = if (pin) KeyboardType.NumberPassword else KeyboardType.Uri, imeAction = ImeAction.Go)
    val transformation = if (pin) PasswordVisualTransformation() else VisualTransformation.None
    val actions = KeyboardActions(onGo = { submit() })
    val field = Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(ControlShape).semantics { contentDescription = label }
    if (SpatialPanel.current) {
        TextField(value = value, onValueChange = change, modifier = field,
            enabled = enabled, textStyle = TextStyle(fontSize = 18.sp), interactionSource = input,
            colors = TextFieldDefaults.textFieldColors(textColor = Ink, backgroundColor = Color.White.copy(alpha = .28f),
                focusedColor = Ink, placeholderColor = Muted, errorColor = Color(0xFF803E38)),
            placeholder = { Label(hint, 17, Muted) }, isError = invalid, visualTransformation = transformation,
            singleLine = true, keyboardOptions = keyboard, keyboardActions = actions)
    } else BasicTextField(value, onValueChange = change,
        modifier = field
            .hoverable(input, enabled = enabled)
            .background(if (focus || hover) Color.White.copy(alpha = .8f) else Color.White.copy(alpha = .28f))
            .border(if (focus) 2.dp else 1.dp, if (focus) Ink else Hairline, ControlShape),
        enabled = enabled, interactionSource = input, singleLine = true, visualTransformation = transformation,
        textStyle = TextStyle(fontSize = 18.sp, color = Ink),
        cursorBrush = SolidColor(Ink),
        keyboardOptions = keyboard, keyboardActions = actions,
        decorationBox = { editor ->
            Box(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Label(hint, 17, Muted)
                editor()
            }
        })
}

@Composable private fun PairingCode(session: RelayApi.Session) {
    key(session) {
        val qr by produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.Default) {
                val size = 384
                val matrix = MultiFormatWriter().encode(session.phoneUrl(), BarcodeFormat.QR_CODE, size, size,
                    mapOf(EncodeHintType.MARGIN to 4))
                val pixels = IntArray(size * size) { i -> if (matrix[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
                Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Label(session.origin + "/phone/", 16)
            Label("配对码 " + session.pairCode, 21, medium = true)
            qr?.let { Image(it.asImageBitmap(), "手机配对二维码", Modifier.size(176.dp)) }
        }
    }
}
