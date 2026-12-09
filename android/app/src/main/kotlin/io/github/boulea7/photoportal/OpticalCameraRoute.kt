package io.github.boulea7.photoportal

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

internal object OpticalCameraRoute {
    private const val LIFETIME = 5 * 60_000L
    private fun preferences(context: Context) = context.getSharedPreferences("optical_camera_route", Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    private fun runtime(context: Context): String {
        val pm = context.packageManager
        val packages = sortedSetOf<String>()
        for (authority in listOf("org.khronos.openxr.runtime_broker", "org.khronos.openxr.system_runtime_broker")) {
            pm.resolveContentProvider(authority, 0)?.packageName?.let(packages::add)
        }
        pm.queryIntentServices(Intent("org.khronos.openxr.OpenXRRuntimeService"), 0)
            .mapNotNullTo(packages) { it.serviceInfo?.packageName }
        return buildString {
            append(Build.FINGERPRINT)
            for (name in packages) {
                val updated = try { pm.getPackageInfo(name, 0).lastUpdateTime } catch (_: PackageManager.NameNotFoundException) { 0L }
                append('|').append(name).append('@').append(updated)
            }
        }
    }

    fun nativeSupport(context: Context): Boolean? {
        val prefs = preferences(context)
        return if (prefs.getString("runtime", null) == runtime(context)) prefs.getBoolean("native", false) else null
    }

    @JvmStatic fun observed(context: Context, available: Boolean) {
        val prefs = preferences(context)
        val signature = runtime(context)
        if (prefs.getString("runtime", null) != signature || prefs.getBoolean("native", false) != available)
            prefs.edit().putString("runtime", signature).putBoolean("native", available).apply()
    }

    @Synchronized fun arm(context: Context, request: Int) {
        preferences(context).edit().putInt("request", request).remove("windowAt").apply()
    }

    // The XR thread publishes before the native Activity finishes. PICO may resume a different
    // library task, or omit onActivityResult altogether. Neither step needs camera pixels.
    @JvmStatic @Synchronized fun transfer(context: Context, request: Int) {
        observed(context, false)
        val prefs = preferences(context)
        if (request != 0 && prefs.getInt("request", 0) == request && !prefs.contains("windowAt")) {
            if (!prefs.edit().putLong("windowAt", System.currentTimeMillis()).commit())
                Log.w("PhotoPortal", "Could not persist the window camera handoff across process restart")
        }
    }

    fun pending(context: Context): Boolean {
        val at = preferences(context).getLong("windowAt", 0L)
        return at > 0 && System.currentTimeMillis() - at in 0L..LIFETIME
    }

    @Synchronized fun clear(context: Context, request: Int = 0) {
        val prefs = preferences(context)
        if (prefs.contains("request") && (request == 0 || request == prefs.getInt("request", 0)))
            prefs.edit().remove("request").remove("windowAt").apply()
    }
}
