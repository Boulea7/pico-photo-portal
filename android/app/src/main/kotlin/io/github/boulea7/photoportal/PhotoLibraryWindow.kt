package io.github.boulea7.photoportal

import android.app.Application
import android.util.Log
import androidx.activity.compose.LocalActivity
import com.pico.spatial.core.platform.SpatialBuild
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.launch

internal object PhotoLibraryWindow {
    @JvmStatic fun register(app: Application): Boolean {
        try {
            // Earlier PICO OS versions can report the same headset brand and tracking permissions.
            if (!SpatialBuild.isSpatialPlatform()) return false
            app.launch {
                DefaultWindowContainer {
                    val host = (LocalActivity.current as? MainActivity)?.photoLibrary
                    PicoTheme { host?.let { PhotoLibraryPanel(it, spatial = true) } }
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
