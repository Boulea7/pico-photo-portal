package io.github.boulea7.photoportal;

import android.content.Intent;
import android.os.Bundle;

import androidx.activity.ComponentActivity;

import com.pico.spatial.ui.platform.stub.delegate.SpatialActivityDelegate;

/** Hosts the headset's library in its launcher window and routes ordinary phones to the sender. */
public final class MainActivity extends ComponentActivity {
    private PhotoLibraryHost library;

    @Override protected void onCreate(Bundle state) {
        boolean spatial = ((PortalApp) getApplication()).spatialWindowReady;
        if (!spatial) setTheme(R.style.PortalTheme);
        super.onCreate(state);
        if (PhoneSenderActivity.forwardIfPhone(this, getIntent())) return;
        if (spatial) {
            // The registered container composes this Activity's host as the delegate installs its content.
            library = new PhotoLibraryHost(this, state);
            SpatialActivityDelegate.Companion.newInstance(this).setSpatialContent();
        } else {
            library = PhotoLibraryHost.preview(this, state);
        }
        if (state == null) library.launcherRecall(getIntent());
        if (hasWindowFocus()) library.panelVisible();
    }

    PhotoLibraryHost getPhotoLibrary() { return library; }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!PhoneSenderActivity.forwardIfPhone(this, intent) && library != null) {
            library.launcherRecall(intent);
            library.acceptImage(intent);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && library != null) library.panelVisible();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (library != null) library.permissionsResult(code);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (library == null || !library.spaceResult(requestCode, data)) super.onActivityResult(requestCode, resultCode, data);
    }
}
