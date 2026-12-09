package io.github.boulea7.photoportal;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;

/** Exercises the real OS 6 launcher and its gallery-to-OpenXR handoff on an idle headset. */
public final class HeadsetWindowInstrumentedTest extends InstrumentationTestCase {
    public void testPublicGalleryOpensInTheHeadset() {
        openGallery(true);
    }

    public void testPublicExhibitOpensInTheHeadset() {
        openGallery(false);
    }

    private void openGallery(boolean align) {
        Instrumentation instrumentation = getInstrumentation();
        PortalApp app = (PortalApp) instrumentation.getTargetContext().getApplicationContext();
        if (!PhoneSenderActivity.isPicoHeadset(app)) return;
        MainActivity library = (MainActivity) instrumentation.startActivitySync(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClass(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        // Registration completes during Application.onCreate, after instrumentation may have started.
        assertTrue("PICO did not register its spatial window.", app.spatialWindowReady);
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PortalXrActivity.class.getName(), null, false);
        PortalXrActivity space = null;
        try {
            instrumentation.runOnMainSync(() -> {
                PhotoLibraryHost host = library.getPhotoLibrary();
                assertNotNull(host);
                PortalPhoto sample = null;
                for (PortalPhoto photo : app.catalog) {
                    if ("naiwa-laugh".equals(photo.id)) { sample = photo; break; }
                }
                assertNotNull(sample);
                host.select(sample);
                host.enter(align);
            });
            space = (PortalXrActivity) instrumentation.waitForMonitorWithTimeout(monitor, 12_000);
            assertNotNull("The gallery did not open its spatial activity.", space);
            assertEquals(align, space.getIntent().getBooleanExtra("align", false));
            // Allow the operator to record the real compositor. Head and hand poses remain untouched.
            SystemClock.sleep(15_000);
            assertFalse("The spatial activity exited before the observation finished.", space.isFinishing());
            instrumentation.runOnMainSync(() -> assertFalse("The library is still drawn over the spatial activity.",
                    library.getWindow().getDecorView().isShown()));
        } finally {
            if (space != null) {
                PortalXrActivity active = space;
                instrumentation.runOnMainSync(active::finish);
            }
            instrumentation.removeMonitor(monitor);
        }
    }
}
