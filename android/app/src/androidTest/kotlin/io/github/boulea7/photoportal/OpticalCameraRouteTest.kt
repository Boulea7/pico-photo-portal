package io.github.boulea7.photoportal

import android.test.InstrumentationTestCase

class OpticalCameraRouteTest : InstrumentationTestCase() {
    fun testOnlyTheCurrentConsentCanTransferToTheSharedWindow() {
        val context = instrumentation.context
        OpticalCameraRoute.arm(context, 901)
        OpticalCameraRoute.arm(context, 902)
        try {
            OpticalCameraRoute.transfer(context, 901)
            assertFalse(OpticalCameraRoute.pending(context))
            OpticalCameraRoute.transfer(context, 902)
            assertTrue(OpticalCameraRoute.pending(context))
            OpticalCameraRoute.clear(context, 901)
            assertTrue(OpticalCameraRoute.pending(context))
            OpticalCameraRoute.clear(context, 902)
            assertFalse(OpticalCameraRoute.pending(context))
            OpticalCameraRoute.transfer(context, 902)
            assertFalse(OpticalCameraRoute.pending(context))
        } finally { OpticalCameraRoute.clear(context) }
    }
}
