package io.github.boulea7.photoportal

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.os.Process
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal enum class LibraryPage(val title: String) {
    Home("拾景"), Gallery("图库"), More("更多"), Phones("连接手机"), Connection("其他连接方式"), LocalSend("从 LocalSend 导入"),
    WindowCapture("窗口取景")
}

internal data class PanelState(
    val photo: PortalPhoto?,
    val sceneNote: String,
    val phones: List<NearbyPhones.Phone>,
    val connectedKey: String?,
    val connecting: Boolean,
    val pending: Boolean,
    val pendingPhone: String?,
    val connectedPhone: String?,
    val connectionNote: String,
    val session: RelayApi.Session?,
    val relays: Set<String>,
    val browserPages: Set<String>,
    val direct: Boolean,
    val muted: Boolean,
    val placed: Boolean,
    val roomDepthAvailable: Boolean,
    val roomDepthOn: Boolean,
    val depthNote: String,
    val permissionNote: String,
)

internal class PhotoLibraryHost(private val activity: ComponentActivity, saved: Bundle?) : DefaultLifecycleObserver {
    val app = activity.application as PortalApp
    private val permissions = SpatialPermissions(activity, app)
    private val relays = RelayDiscovery(activity) { activity.runOnUiThread { refresh() } }
    private val subscriber = PortalApp.Listener { refresh() }
    private var started = false
    private val restore = activity.savedStateRegistry.consumeRestoredStateForKey("photo-library")
    private var acceptedShare = restore?.takeIf {
        it.getLong("processStart", -1) == Process.getStartElapsedRealtime()
    }?.getString("acceptedShare")
    var page by mutableStateOf(LibraryPage.entries.firstOrNull { it.name == restore?.getString("page") } ?: LibraryPage.Home)
        private set
    var connectionParent by mutableStateOf(if (restore?.getBoolean("fromPhones") == true) LibraryPage.Phones else LibraryPage.More)
        private set
    var phoneHelp by mutableStateOf(false)
    val entering get() = LibraryXrWindow.occupied
    private var xrRequest = restore?.getInt("xrRequest") ?: 0
    var xrAfterSheet by mutableStateOf<Intent?>(null)
        private set
    private var legacyXrResult = restore?.getBoolean("entering") == true && !restore.containsKey("xrRequest")
    private var opticalPickup = restore?.getBoolean("opticalPickup") ?: false
    private var pendingCameraPickup = restore?.getBoolean("pendingCameraPickup") ?: false
    var cameraSettingsNeeded by mutableStateOf(restore?.getBoolean("cameraSettingsNeeded") ?: false)
        private set
    val windowPickup = WindowPhotoPickup(activity, ::canTakeWindowPhoto) { enter(align = true) }
    private val focusChange = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused && page == LibraryPage.WindowCapture) windowPickup.clear()
    }
    var error by mutableStateOf("")
        private set
    var state by mutableStateOf(snapshot())
        private set

    fun spaceResult(request: Int, data: Intent?): Boolean {
        if (!LibraryXrWindow.ownsCode(request)) return false
        val completed = LibraryXrWindow.returned(request)
        if (request != xrRequest) return true
        xrRequest = 0
        if (!completed) { opticalPickup = false; return true }
        finishSpace(data, request)
        return true
    }

    private fun finishSpace(data: Intent?, request: Int = 0) {
        val detail = data?.getStringExtra("xrError")
        if (detail != null) {
            if (opticalPickup && data.getBooleanExtra("spatialMlFallback", false) &&
                app.spatialWindowReady && permissions.cameraGranted()) {
                if (request == 0) show(LibraryPage.WindowCapture) else {
                    OpticalCameraRoute.transfer(app, request)
                    panelVisible()
                }
            } else if (opticalPickup || data.getBooleanExtra("opticalCapture", false)) {
                opticalFallback(detail)
            } else {
                error = "空间暂时无法打开。" + detail
            }
        }
        opticalPickup = false
        refresh()
    }

    init {
        // Keep the previous ActivityResultRegistry slot for upgrades with an XR result or picker in flight.
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (legacyXrResult && !entering && xrRequest == 0) {
                legacyXrResult = false
                finishSpace(result.data)
            }
        }
    }
    private val documents = activity.registerForActivityResult(ActivityResultContracts.OpenDocument(), ::importPicked)
    private val photos = activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia(), ::importPicked)

    private fun importPicked(uri: Uri?) {
        if (uri?.scheme == "content") {
            show(LibraryPage.Home)
            app.importImage(uri)
        }
    }
    private val back = object : OnBackPressedCallback(page != LibraryPage.Home) {
        override fun handleOnBackPressed() = previous()
    }

    init {
        LibraryXrWindow.install(app)
        activity.lifecycle.addObserver(this)
        activity.onBackPressedDispatcher.addCallback(activity, back)
        activity.savedStateRegistry.registerSavedStateProvider("photo-library") {
            Bundle().apply {
                putString("page", page.name)
                putInt("xrRequest", xrRequest)
                putBoolean("opticalPickup", opticalPickup)
                putBoolean("pendingCameraPickup", pendingCameraPickup)
                putBoolean("cameraSettingsNeeded", cameraSettingsNeeded)
                putLong("processStart", Process.getStartElapsedRealtime())
                putString("acceptedShare", acceptedShare)
                putBoolean("fromPhones", connectionParent == LibraryPage.Phones)
            }
        }
        // A recreated window reuses the in-flight import. A new process can reopen the original grant.
        sharedImage(activity.intent)?.let { if (saved == null || it.toString() != acceptedShare) importShare(it) }
    }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focusChange)
        app.attach(subscriber)
        app.startPhoneDiscovery(relays)
        relays.start()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        if (xrAfterSheet != null) cancelLaunch(xrRequest)
        activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(focusChange)
        windowPickup.clear()
        relays.stop()
        app.stopPhoneDiscovery()
        app.detach(subscriber)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        if (activity.isFinishing) app.finishHeadsetSession()
    }

    fun panelVisible() {
        activity.window.decorView.post {
            if (activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed) {
                permissions.onPanelVisible()
                refresh()
                if (started && !entering && page != LibraryPage.WindowCapture && OpticalCameraRoute.pending(app)) {
                    if (app.spatialWindowReady && permissions.cameraGranted()) {
                        show(LibraryPage.WindowCapture)
                    } else {
                        OpticalCameraRoute.clear(app)
                        cameraSettingsFallback()
                    }
                } else if (pendingCameraPickup && permissions.cameraGranted()) pickVisiblePhoto()
            }
        }
    }

    fun permissionsResult(request: Int) {
        if (!permissions.onResult(request)) return
        refresh()
        if (pendingCameraPickup) {
            if (permissions.cameraGranted()) panelVisible() else cameraSettingsFallback()
        }
    }

    fun acceptImage(intent: Intent?) {
        sharedImage(intent)?.let(::importShare)
    }

    fun launcherRecall(intent: Intent?) {
        if (intent?.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) return
        if (OpticalCameraRoute.pending(app)) {
            panelVisible()
            return
        }
        if (recallSpace()) {
            OpticalCameraRoute.clear(app)
            show(LibraryPage.Home)
        }
    }

    private fun recallSpace(): Boolean {
        if (!LibraryXrWindow.recall(activity)) return false
        legacyXrResult = false
        xrRequest = 0
        opticalPickup = false
        xrAfterSheet = null
        return true
    }

    @Suppress("DEPRECATION")
    private fun sharedImage(intent: Intent?): Uri? {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (intent.type?.startsWith("image/") == true) {
                (intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            } else null
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" }
    }

    private fun importShare(uri: Uri) {
        recallSpace()
        acceptedShare = uri.toString()
        OpticalCameraRoute.clear(app)
        show(LibraryPage.Home)
        app.importImage(uri)
    }

    private fun snapshot(): PanelState {
        val phones = app.nearbyPhones().toList()
        return PanelState(
            app.photo, app.sceneNote, phones, phones.firstOrNull(app::isConnectedPhone)?.key, app.connecting,
            app.phonePending, app.pendingPhoneName(), app.connectedPhone, app.connectionNote, app.session,
            relays.addresses().filterNot { app.direct && it == app.session?.origin }.toSet(),
            app.browserPages(), app.direct,
            app.muted, app.phase == 2, permissions.supportsRoomDepth(), app.useRoomDepth && permissions.roomDepthGranted(),
            app.roomDepthStatus, permissions.missingSummary(),
        )
    }

    private fun refresh() { state = snapshot() }

    fun previous() = show(when (page) {
        LibraryPage.LocalSend -> LibraryPage.Connection
        LibraryPage.Connection -> connectionParent
        else -> LibraryPage.Home
    })

    fun show(next: LibraryPage) {
        if (page == LibraryPage.WindowCapture && next != page) {
            windowPickup.clear()
            OpticalCameraRoute.clear(app)
        }
        pendingCameraPickup = false
        cameraSettingsNeeded = false
        if (next == LibraryPage.Connection && page in setOf(LibraryPage.More, LibraryPage.Phones)) connectionParent = page
        page = next
        error = ""
        back.isEnabled = next != LibraryPage.Home
    }

    fun showPhones(help: Boolean = false) {
        phoneHelp = help
        show(LibraryPage.Phones)
    }

    fun askPhone(phone: NearbyPhones.Phone) {
        showPhones()
        app.connectPhone(phone)
    }

    fun retryDiscovery() {
        if (!started || app.phonePending) return
        relays.stop()
        app.stopPhoneDiscovery()
        relays.start()
        app.startPhoneDiscovery(relays)
    }

    fun openImage() {
        try {
            photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: ActivityNotFoundException) {
            try { documents.launch(arrayOf("image/*")) }
            catch (_: ActivityNotFoundException) { error = "未找到系统相册。可以在手机上选择照片。" }
        }
    }

    fun select(photo: PortalPhoto) { app.select(photo); show(LibraryPage.Home) }

    fun enter(align: Boolean = false) {
        if (entering || (app.photo == null && app.connectedPhone == null)) return
        launchSpace(align, optical = false)
    }

    fun pickVisiblePhoto() {
        if (entering) return
        if (!app.spatialWindowReady) {
            opticalFallback("此设备未提供眼前照片拾取。")
            return
        }
        if (!permissions.cameraGranted()) {
            pendingCameraPickup = true
            if (!permissions.requestCameraForPickup()) cameraSettingsFallback()
            return
        }
        pendingCameraPickup = false
        if (OpticalCameraRoute.nativeSupport(app) == true) launchSpace(align = false, optical = true)
        else show(LibraryPage.WindowCapture)
    }

    fun canTryNativeCamera() = OpticalCameraRoute.nativeSupport(app) != false

    fun tryNativeCamera() {
        if (!entering && canTakeWindowPhoto() && windowPickup.failed && canTryNativeCamera())
            launchSpace(align = false, optical = true)
    }

    private fun cameraSettingsFallback() {
        opticalFallback("未获得相机权限。可在应用权限设置中开启后继续取景。")
        cameraSettingsNeeded = true
    }

    fun cameraSettings() {
        pendingCameraPickup = true
        permissions.openSettings()
    }

    private fun canTakeWindowPhoto() = page == LibraryPage.WindowCapture && started && !entering &&
        !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() &&
        app.spatialWindowReady && permissions.cameraGranted()

    private fun opticalFallback(reason: String) {
        showPhones(help = true)
        error = reason + "也可从手机选图发送。"
    }

    private fun launchSpace(align: Boolean, optical: Boolean) {
        val request = LibraryXrWindow.begin(xrRequest)
        if (request == 0) return
        legacyXrResult = false
        xrRequest = request
        opticalPickup = optical
        val closingSheet = app.spatialWindowReady && page in setOf(LibraryPage.Phones, LibraryPage.Connection, LibraryPage.LocalSend)
        show(LibraryPage.Home)
        if (optical) OpticalCameraRoute.arm(app, request) else OpticalCameraRoute.clear(app)
        val intent = Intent(activity, PortalXrActivity::class.java).putExtra("align", align).putExtra(LibraryXrWindow.EXTRA, request)
        if (optical) intent.putExtra("opticalCapture", true)
        if (closingSheet) xrAfterSheet = intent else startSpace(intent)
    }

    fun sheetClosed(intent: Intent) {
        if (xrAfterSheet !== intent) return
        xrAfterSheet = null
        val request = intent.getIntExtra(LibraryXrWindow.EXTRA, 0)
        if (!LibraryXrWindow.awaitingLaunch(request)) {
            if (xrRequest == request) { xrRequest = 0; opticalPickup = false }
            return
        }
        startSpace(intent)
    }

    private fun cancelLaunch(request: Int) {
        LibraryXrWindow.returned(request)
        OpticalCameraRoute.clear(app, request)
        xrRequest = 0
        opticalPickup = false
        xrAfterSheet = null
    }

    @Suppress("DEPRECATION")
    private fun startSpace(intent: Intent) {
        val request = intent.getIntExtra(LibraryXrWindow.EXTRA, 0)
        try {
            activity.startActivityForResult(intent, request)
        } catch (_: ActivityNotFoundException) {
            val optical = opticalPickup
            cancelLaunch(request)
            if (optical) opticalFallback("未找到空间查看器。") else error = "未找到空间查看器。"
        }
    }

    fun toggleDepth() { permissions.setRoomDepthEnabled(!state.roomDepthOn); refresh() }
    fun settings() = permissions.openSettings()

    companion object {
        @JvmStatic fun preview(activity: ComponentActivity, saved: Bundle?): PhotoLibraryHost {
            val host = PhotoLibraryHost(activity, saved)
            activity.setContent { PhotoLibraryPanel(host, spatial = false) }
            return host
        }
    }
}
