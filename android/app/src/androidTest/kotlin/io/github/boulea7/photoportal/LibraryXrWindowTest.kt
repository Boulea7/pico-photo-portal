package io.github.boulea7.photoportal

import android.app.Activity
import android.test.InstrumentationTestCase

class LibraryXrWindowTest : InstrumentationTestCase() {
    fun testLauncherRecallBeforeTheNativeWindowStartsRejectsItsLateResult() {
        runTestOnUiThread {
            val owner = object : Activity() {
                var finishedRequest = 0
                override fun finishActivity(requestCode: Int) { finishedRequest = requestCode }
            }
            assertFalse(LibraryXrWindow.occupied)
            val initial = LibraryXrWindow.begin(0)
            assertTrue(LibraryXrWindow.ownsCode(initial))
            assertEquals(0, LibraryXrWindow.begin(initial))
            assertTrue(LibraryXrWindow.recall(owner))
            assertEquals(initial, owner.finishedRequest)
            assertFalse(LibraryXrWindow.occupied)
            val next = LibraryXrWindow.begin(initial)
            try {
                assertTrue(next != initial && LibraryXrWindow.ownsCode(next))
                assertFalse(LibraryXrWindow.returned(initial))
                assertTrue(LibraryXrWindow.occupied)
            } finally { LibraryXrWindow.returned(next) }
            assertFalse(LibraryXrWindow.occupied)
        }
    }
}
