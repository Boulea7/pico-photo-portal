package io.github.boulea7.photoportal

import android.content.Intent
import android.graphics.Rect
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import java.net.InetAddress
import java.net.URI

class PhoneConnectionPanelTest : InstrumentationTestCase() {
    fun testWebAddressIsOptInAndNearbyPhonesAppearFirst() {
        val webOption = "手机上打开拾景网页"
        val loopback = InetAddress.getLoopbackAddress()
        val hostAddress = requireNotNull(loopback.hostAddress)
        val webAddress = URI("http", null, hostAddress, -1, "/phone/", null, null).toASCIIString()
        val phone = NearbyPhones.Phone("sample", NsdServiceInfo().apply {
            serviceName = "测试手机"
            port = 8080
        }, loopback)
        val intent = Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("headset", true)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            lateinit var state: MutableState<PanelState>
            runTestOnUiThread {
                val host = activity.photoLibrary
                // Feed the real panel a directory snapshot so this test needs no other device.
                state = mutableStateOf(host.state.copy(photo = null, phones = emptyList(), connectedKey = null,
                    connecting = false, pending = false, pendingPhone = null, connectedPhone = null,
                    connectionNote = "", session = null, browserPages = setOf(webAddress), direct = false))
                activity.setContent { PhoneConnectionPanel(host, state.value, Modifier.fillMaxSize().panelScroll()) }
            }

            val closed = awaitPanel("collapsed web option") { it.label(webOption) != null }
            assertNull(closed.label(hostAddress))
            click(closed.label(webOption)!!)
            val expanded = awaitPanel("expanded address") { it.label(webAddress) != null }
            click(expanded.label(webOption)!!)
            awaitPanel("hidden address") { it.label(webOption) != null && it.label(hostAddress) == null }

            runTestOnUiThread { state.value = state.value.copy(phones = listOf(phone)) }
            val discovered = awaitPanel("named phone") { it.label(phone.name) != null }
            val phoneRow = buttonFor(discovered.label(phone.name)!!)
            val webRow = buttonFor(discovered.label(webOption)!!)
            val phoneBounds = Rect().also(phoneRow::getBoundsInScreen)
            val webBounds = Rect().also(webRow::getBoundsInScreen)
            assertTrue("Phone name should precede the manual web option", phoneBounds.top < webBounds.top)
            assertNull(discovered.label(hostAddress))

            runTestOnUiThread { state.value = state.value.copy(phones = emptyList()) }
            awaitPanel("departed phone") { it.label(webOption) != null && it.label(phone.name) == null }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun awaitPanel(description: String, ready: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root?.packageName == instrumentation.targetContext.packageName && ready(root)) return root
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun AccessibilityNodeInfo.label(value: String): AccessibilityNodeInfo? {
        if (text?.contains(value) == true || contentDescription?.contains(value) == true) return this
        for (index in 0 until childCount) getChild(index)?.label(value)?.let { return it }
        return null
    }

    private fun buttonFor(label: AccessibilityNodeInfo): AccessibilityNodeInfo =
        generateSequence(label) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
            ?: throw AssertionError("No enabled button for ${label.text}")

    private fun click(label: AccessibilityNodeInfo) {
        assertTrue(buttonFor(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
}
