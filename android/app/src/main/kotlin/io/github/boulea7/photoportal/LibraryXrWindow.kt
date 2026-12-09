package io.github.boulea7.photoportal

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Main-thread ownership of the app's single native XR window across launcher instances. */
internal object LibraryXrWindow : Application.ActivityLifecycleCallbacks {
    const val EXTRA = "libraryXrRequest"
    private const val FIRST = 0x4000
    private const val LAST = 0x7fff
    private var application: Application? = null
    private var child: Activity? = null
    private var current = 0
    private var sequence = FIRST
    private val recalled = mutableSetOf<Int>()
    var occupied by mutableStateOf(false)
        private set

    @JvmStatic fun install(app: Application) {
        if (application === app) return
        application?.unregisterActivityLifecycleCallbacks(this)
        application = app
        child = null
        current = 0
        recalled.clear()
        occupied = false
        app.registerActivityLifecycleCallbacks(this)
    }

    fun begin(previous: Int): Int {
        if (occupied) return 0
        do { sequence = if (sequence == LAST) FIRST else sequence + 1 } while (sequence == previous)
        recalled.remove(sequence)
        current = sequence
        occupied = true
        return current
    }

    fun ownsCode(code: Int) = code in FIRST..LAST

    fun awaitingLaunch(code: Int) = occupied && current == code && child == null

    fun returned(code: Int): Boolean {
        if (code == current && (child == null || child?.isFinishing == true)) {
            if (child == null) {
                current = 0
                occupied = false
            }
            PhotoLibraryWindow.hideForXr(false)
        }
        return !recalled.contains(code)
    }

    fun recall(library: Activity): Boolean {
        if (!occupied || child?.isFinishing == true) return false
        val code = current
        if (ownsCode(code)) {
            recalled.add(code)
            library.finishActivity(code)
        }
        // PICO can restore the library in another task. Its Activity token may differ from the caller.
        val existing = child
        if (existing != null) existing.finish()
        else { current = 0; occupied = false }
        PhotoLibraryWindow.hideForXr(false)
        return true
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        if (activity is PortalXrActivity) attachNativeWindow(activity, activity.intent.getIntExtra(EXTRA, 0))
    }

    fun attachNativeWindow(activity: Activity, code: Int) {
        if (recalled.contains(code) || child != null || current != 0 && current != code) {
            activity.finish()
            return
        }
        child = activity
        current = code
        occupied = true
        PhotoLibraryWindow.hideForXr(true)
    }

    override fun onActivityPostDestroyed(activity: Activity) {
        if (child !== activity) return
        child = null
        if (!activity.isChangingConfigurations) {
            current = 0
            occupied = false
            PhotoLibraryWindow.hideForXr(false)
        }
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) PhotoLibraryWindow.retryMaterial(activity)
    }
    override fun onActivityPaused(activity: Activity) {
        if (activity === child && activity.isFinishing) PhotoLibraryWindow.hideForXr(false)
    }
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is MainActivity) PhotoLibraryWindow.detach(activity)
    }
}
