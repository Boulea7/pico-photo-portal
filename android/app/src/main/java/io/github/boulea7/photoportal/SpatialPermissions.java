package io.github.boulea7.photoportal;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

final class SpatialPermissions {
    private enum Feature {
        HAND("com.picovr.permission.HAND_TRACKING", "手部关节追踪"),
        EYE("com.picovr.permission.EYE_TRACKING", "视线瞄准"),
        ROOM(PortalApp.ROOM_PERMISSION, "房间深度遮挡"),
        CAMERA(Manifest.permission.CAMERA, "相机拾取眼前照片");

        final String permission, label;

        Feature(String permission, String label) {
            this.permission = permission;
            this.label = label;
        }
    }

    private static final int REQUEST = 33;
    private static final int CAMERA_PICKUP_REQUEST = 34;
    private static final String CAMERA_PICKUP_ASKED = "camera_pickup_asked";
    private final Activity activity;
    private final PortalApp app;
    private final SharedPreferences history;
    private final EnumSet<Feature> supported = EnumSet.noneOf(Feature.class);
    private final EnumSet<Feature> granted = EnumSet.noneOf(Feature.class);
    private boolean requesting, dispatchFailed;

    SpatialPermissions(Activity activity, PortalApp app) {
        this.activity = activity;
        this.app = app;
        history = activity.getSharedPreferences("spatial_permission_requests", Activity.MODE_PRIVATE);
        for (Feature feature : Feature.values()) {
            if (feature == Feature.CAMERA) {
                // CAMERA is an Android platform permission. Only the OS 6 optical picker consumes it.
                if (app.spatialWindowReady) supported.add(feature);
                continue;
            }
            try {
                PermissionInfo info = activity.getPackageManager().getPermissionInfo(feature.permission, 0);
                if (info.getProtection() == PermissionInfo.PROTECTION_DANGEROUS || isGranted(feature))
                    supported.add(feature);
            } catch (PackageManager.NameNotFoundException ignored) {
                // This OS does not define the permission.
            }
        }
        readGrants();
    }

    void onPanelVisible() {
        if (!activity.hasWindowFocus() || activity.isFinishing() || activity.isDestroyed() || requesting) return;
        readGrants();
        if (dispatchFailed) return;
        List<String> missing = new ArrayList<>();
        List<String> acknowledged = new ArrayList<>();
        for (Feature feature : supported) {
            if ((feature == Feature.ROOM && !app.useRoomDepth) || history.contains(feature.permission)) continue;
            // Preserve decisions made in Settings or before the first-run flow was introduced.
            if (granted.contains(feature) || activity.shouldShowRequestPermissionRationale(feature.permission))
                acknowledged.add(feature.permission);
            else
                missing.add(feature.permission);
        }
        if (!missing.isEmpty()) {
            requesting = true;
            try {
                activity.requestPermissions(missing.toArray(new String[0]), REQUEST);
                // Remember the dispatched batch even if the OS recreates this Activity before the result.
                acknowledged.addAll(missing);
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                requesting = false;
                dispatchFailed = true;
            }
        }
        if (!acknowledged.isEmpty()) {
            SharedPreferences.Editor known = history.edit();
            for (String permission : acknowledged) known.putBoolean(permission, true);
            known.apply();
        }
    }

    boolean onResult(int request) {
        if (request != REQUEST && request != CAMERA_PICKUP_REQUEST) return false;
        requesting = false;
        readGrants();
        return true;
    }

    boolean supportsRoomDepth() { return supported.contains(Feature.ROOM); }
    boolean roomDepthGranted() { return granted.contains(Feature.ROOM); }
    boolean cameraGranted() { return supported.contains(Feature.CAMERA) && isGranted(Feature.CAMERA); }

    boolean requestCameraForPickup() {
        if (!supported.contains(Feature.CAMERA)) return false;
        if (requesting) return true;
        String camera = Feature.CAMERA.permission;
        try {
            if (activity.getPackageManager().isPermissionRevokedByPolicy(camera, activity.getPackageName())) return false;
            // Dismissing the initial system sheet can leave rationale=false. Allow a single explicit retry.
            if (history.getBoolean(CAMERA_PICKUP_ASKED, false) && !activity.shouldShowRequestPermissionRationale(camera))
                return false;
            requesting = true;
            activity.requestPermissions(new String[]{camera}, CAMERA_PICKUP_REQUEST);
            history.edit().putBoolean(camera, true).putBoolean(CAMERA_PICKUP_ASKED, true).apply();
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            requesting = false;
            return false;
        }
    }

    void setRoomDepthEnabled(boolean enabled) {
        app.useRoomDepth(enabled);
        if (enabled && supportsRoomDepth() && !roomDepthGranted()) {
            if (history.contains(Feature.ROOM.permission) || dispatchFailed) openSettings();
            else onPanelVisible();
        }
    }

    String missingSummary() {
        if (requesting) return "";
        List<String> labels = new ArrayList<>();
        for (Feature feature : supported) {
            if (feature == Feature.ROOM && !app.useRoomDepth) continue;
            if (!granted.contains(feature) && (history.contains(feature.permission) || dispatchFailed))
                labels.add(feature.label);
        }
        return labels.isEmpty() ? "" : "尚未授权" + String.join("、", labels) + "。";
    }

    void openSettings() {
        Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.getPackageName(), null));
        try {
            activity.startActivity(settings);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(activity, "请在系统设置的应用权限中找到「拾景」。", Toast.LENGTH_LONG).show();
        }
    }

    private boolean isGranted(Feature feature) {
        return activity.checkSelfPermission(feature.permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void readGrants() {
        granted.clear();
        for (Feature feature : supported) {
            if (isGranted(feature)) granted.add(feature);
        }
    }
}
