package io.github.boulea7.photoportal

import android.app.Activity
import android.test.InstrumentationTestCase

class LibraryXrWindowTest : InstrumentationTestCase() {
    fun testMatchingResultRestoresLibraryBeforeNativeDestructionAndOldResultCannotRevealNextSession() {
        runTestOnUiThread {
            val first = object : Activity() {
                var closing = false
                override fun isFinishing() = closing
            }
            val second = Activity()
            val firstRequest = LibraryXrWindow.begin(0)
            try {
                LibraryXrWindow.attachNativeWindow(first, firstRequest)
                assertTrue(PhotoLibraryWindow.hiddenForXr)
                first.closing = true
                assertTrue(LibraryXrWindow.returned(firstRequest))
                assertFalse(PhotoLibraryWindow.hiddenForXr)
                assertTrue(LibraryXrWindow.occupied)
                LibraryXrWindow.onActivityPostDestroyed(first)
                val next = LibraryXrWindow.begin(firstRequest)
                assertTrue(LibraryXrWindow.ownsCode(next) && next != firstRequest)
                LibraryXrWindow.attachNativeWindow(second, next)
                LibraryXrWindow.returned(firstRequest)
                assertTrue(PhotoLibraryWindow.hiddenForXr)
                assertTrue(LibraryXrWindow.occupied)
            } finally {
                LibraryXrWindow.onActivityPostDestroyed(first)
                LibraryXrWindow.onActivityPostDestroyed(second)
            }
            assertFalse(PhotoLibraryWindow.hiddenForXr)
            assertFalse(LibraryXrWindow.occupied)
        }
    }

    fun testLauncherRecallBeforeTheNativeWindowStartsRejectsItsLateResult() {
        runTestOnUiThread {
            val owner = object : Activity() {
                var finishedRequest = 0
                override fun finishActivity(requestCode: Int) { finishedRequest = requestCode }
            }
            assertFalse(LibraryXrWindow.occupied)
            val initial = LibraryXrWindow.begin(0)
            assertTrue(LibraryXrWindow.ownsCode(initial))
            assertTrue(LibraryXrWindow.awaitingLaunch(initial))
            assertEquals(0, LibraryXrWindow.begin(initial))
            assertTrue(LibraryXrWindow.recall(owner))
            assertEquals(initial, owner.finishedRequest)
            assertFalse(LibraryXrWindow.occupied)
            val next = LibraryXrWindow.begin(initial)
            try {
                assertTrue(next != initial && LibraryXrWindow.ownsCode(next))
                assertFalse(LibraryXrWindow.awaitingLaunch(initial))
                assertTrue(LibraryXrWindow.awaitingLaunch(next))
                assertFalse(LibraryXrWindow.returned(initial))
                assertTrue(LibraryXrWindow.occupied)
            } finally { LibraryXrWindow.returned(next) }
            assertFalse(LibraryXrWindow.occupied)
        }
    }
}
