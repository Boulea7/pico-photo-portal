package io.github.boulea7.photoportal

import android.app.Application
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.pico.spatial.core.platform.SpatialBuild
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater
import com.pico.spatial.ui.platform.containers.WindowContainerParamsUpdater
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal object PhotoLibraryWindow {
    private class LibraryWindow(val params: WindowContainerParamsUpdater) {
        var retryMaterial = false
    }

    private val windows = mutableMapOf<MainActivity, LibraryWindow>()
    var hiddenForXr by mutableStateOf(false)
        private set

    private fun attach(activity: MainActivity, params: WindowContainerParamsUpdater) {
        val previous = windows[activity]
        if (previous?.params === params) return
        val window = LibraryWindow(params)
        windows[activity] = window
        if (hiddenForXr || previous?.retryMaterial == true) setVisible(activity, window, !hiddenForXr)
    }

    fun detach(activity: MainActivity) { windows.remove(activity) }

    fun retryMaterial(activity: MainActivity) {
        val window = windows[activity] ?: return
        if (window.retryMaterial) setVisible(activity, window, !hiddenForXr)
    }

    fun hideForXr(hide: Boolean) {
        val changed = hiddenForXr != hide
        hiddenForXr = hide
        windows.forEach { (activity, window) ->
            if (changed || window.retryMaterial) setVisible(activity, window, !hide)
        }
    }

    private fun setVisible(activity: MainActivity, window: LibraryWindow, visible: Boolean) {
        // Native OpenXR is not a Spatial SDK Stage. Keep the result-owning Activity alive and
        // update its Window directly, even when its Compose frame clock is paused by the headset.
        activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = window.params.toggleMaterialBackground(visible)
            if (windows[activity] !== window || hiddenForXr == visible) return@launch
            window.retryMaterial = result is WindowContainerParamsUpdater.UpdateResult.Failure
            if (result is WindowContainerParamsUpdater.UpdateResult.Failure)
                Log.w("PhotoPortal", "Could not change library window material: ${result.reason}")
        }
        activity.setVisible(visible)
    }

    @JvmStatic fun register(app: Application): Boolean {
        try {
            // Earlier PICO OS versions can report the same headset brand and tracking permissions.
            if (!SpatialBuild.isSpatialPlatform()) return false
            app.launch {
                DefaultWindowContainer {
                    val activity = LocalActivity.current as? MainActivity ?: return@DefaultWindowContainer
                    val host = activity.photoLibrary ?: return@DefaultWindowContainer
                    val params = LocalWindowContainerParamsUpdater.current
                    SideEffect { attach(activity, params) }
                    if (!hiddenForXr) PicoTheme { PhotoLibraryPanel(host, spatial = true) }
                    // Sheet has its own Dialog window. Dispatch after Compose has dismissed it.
                    host.xrAfterSheet?.let { intent -> SideEffect { host.sheetClosed(intent) } }
                }
            }
            return true
        } catch (unsupported: LinkageError) {
            Log.i("PhotoPortal", "Spatial runtime unavailable (${unsupported.javaClass.simpleName})")
        } catch (unavailable: RuntimeException) {
            Log.i("PhotoPortal", "Spatial window registration unavailable (${unavailable.javaClass.simpleName})")
        }
        return false
    }
}
