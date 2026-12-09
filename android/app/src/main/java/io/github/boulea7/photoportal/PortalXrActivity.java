package io.github.boulea7.photoportal;

import android.app.NativeActivity;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Bundle;

import io.github.boulea7.photoportal.depth.DeviceDepth;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PortalXrActivity extends NativeActivity {
    static { System.loadLibrary("photoportal"); }
    private static native void submitPhoto(long sceneId, int width, int height, byte[] rgba);
    private static native void clearPhoto(long sceneId);
    private static native void beginPhotoSource(long sceneId, boolean physical);
    private static native void setPhysicalSource(long sceneId, boolean physical);
    private static native boolean usesScene(long sceneId);
    private static native boolean needsActiveSplats(long sceneId);
    private static native void submitSplats(long sceneId, byte[] bytes, float fx, float fy, float cx, float cy,
                                           int width, int height, boolean onlyIfMissing);
    private static native void submitPhase(long sceneId, int phase, float x, float y, float progress);
    private static native void setDisplayAlignment(boolean enabled);
    private static native void submitAlignmentHint(int w, int h, byte[] rgba);

    private final ExecutorService decode = Executors.newSingleThreadExecutor();
    private final ExecutorService reconstruction = Executors.newSingleThreadExecutor();
    private final ExecutorService hints = Executors.newSingleThreadExecutor();
    private final PortalApp.Listener changes = this::synchronize;
    private PortalApp app;
    private volatile long wanted, uploaded;
    private volatile long opticalAttempt;
    private long acceptingCrop;
    private boolean firstSource = true, changingMode;
    private volatile boolean closed, xrForeground;
    private volatile boolean roomDepthPermitted;
    private volatile String hintText;
    private String geometry;
    private PortalPhoto offered, replaced;
    private long recoveryGeneration;
    private int lastPhase = -1;
    private float lastX, lastY, lastProgress;

    @Override protected void onCreate(Bundle savedInstanceState) {
        app = (PortalApp) getApplication();
        selectMode(getIntent());
        super.onCreate(savedInstanceState);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        selectMode(intent);
        synchronize();
    }

    private void selectMode(Intent intent) {
        changingMode = true;
        if (opticalAttempt != 0) app.endOpticalCapture(opticalAttempt);
        opticalAttempt = intent.getBooleanExtra("opticalCapture", false) ? app.beginOpticalCapture() : 0;
        firstSource = true;
        wanted = uploaded = 0;
        acceptingCrop = 0;
        offered = replaced = null;
        geometry = hintText = null;
        setDisplayAlignment(opticalAttempt == 0 && intent.getBooleanExtra("align", false));
        if (opticalAttempt != 0) {
            wanted = opticalAttempt;
            beginPhotoSource(wanted, true);
            clearPhoto(wanted);
            firstSource = false;
        }
        changingMode = false;
    }

    @Override protected void onStart() {
        super.onStart();
        app.attach(changes);
    }

    @Override protected void onStop() {
        app.detach(changes);
        super.onStop();
    }

    @Override protected void onResume() {
        xrForeground = true;
        roomDepthPermitted = app.useRoomDepth && checkSelfPermission(PortalApp.ROOM_PERMISSION) == PackageManager.PERMISSION_GRANTED;
        super.onResume();
    }

    @Override protected void onPause() {
        xrForeground = false;
        roomDepthPermitted = false;
        super.onPause();
    }

    public boolean canUseEnvironmentDepth() { return roomDepthPermitted; }

    public void onEnvironmentDepthStatus(String status) {
        runOnUiThread(() -> {
            if (closed) return;
            app.roomDepthStatus = switch (status) {
                case "active" -> "上次会话已使用房间深度遮挡";
                case "unsupported" -> "此运行时未提供房间深度";
                case "permission" -> "尚未授权使用房间深度";
                case "pending" -> "正在等待房间深度";
                default -> "上次会话未取得房间深度";
            };
            app.changed();
        });
    }

    @Override protected void onDestroy() {
        closed = true;
        if (opticalAttempt != 0) app.endOpticalCapture(opticalAttempt);
        decode.shutdownNow();
        reconstruction.shutdownNow();
        hints.shutdownNow();
        super.onDestroy();
    }

    private void synchronize() {
        if (closed || changingMode) return;
        final boolean optical = opticalAttempt != 0;
        PortalApp.OpticalCapture capture = optical ? app.opticalCapture(opticalAttempt) : null;
        PortalPhoto photo = optical ? (capture == null ? null : capture.photo) : app.photo;
        if (photo == null) {
            if (!optical && app.emptyGeneration != 0 && wanted != app.emptyGeneration) {
                wanted = app.emptyGeneration;
                offered = replaced = null;
                if (firstSource) { beginPhotoSource(wanted, true); firstSource = false; }
                clearPhoto(wanted);
            }
            return;
        }
        if (wanted != photo.generation) {
            // A poll can publish B in the main queue just before the GL thread's
            // lift callback for A. Keep its file until the renderer identifies the pinch.
            if (photo.remoteId == null) replaced = null;
            else if (replaced == null || !needsActiveSplats(replaced.generation))
                replaced = offered != null && offered.remoteId != null && offered.geometry == null ? offered : null;
            wanted = photo.generation;
            boolean physical = optical || photo.windowCrop || photo.remoteId != null;
            if (firstSource) { beginPhotoSource(wanted, physical); firstSource = false; }
            else setPhysicalSource(wanted, physical);
            geometry = null;
            lastPhase = -1;
            decode.execute(() -> {
                if (!current(photo)) return;
                try {
                    Bitmap bitmap = photo.decode(this, 1600);
                    try {
                        byte[] rgba = PortalPhoto.rgba(bitmap);
                        if (!current(photo)) return;
                        submitPhoto(photo.generation, bitmap.getWidth(), bitmap.getHeight(), rgba);
                        uploaded = photo.generation;
                    } finally { bitmap.recycle(); }
                    runOnUiThread(() -> { if (current(photo)) phaseChanged(); });
                } catch (Exception failure) { assetError(photo, "这张照片未能解码，请重新选择。"); }
            });
        }
        offered = photo;
        if (!optical) {
            completeCapturedPhoto(app.heldPhotoNeedingGeometry());
            completeCapturedPhoto(replaced);
        }
        if (photo.geometry != null && !photo.geometry.equals(geometry)) {
            geometry = photo.geometry;
            decode.execute(() -> {
                // A room placement can still be waiting for its geometry after
                // the phone starts offering another image.
                if (closed || !usesScene(photo.generation)) return;
                try { readGeometry(photo); }
                catch (Exception failure) { assetError(photo, "高斯场景读取失败，现显示照片预览。"); }
            });
        }
        phaseChanged();
    }

    private void readGeometry(PortalPhoto photo) throws Exception {
        try (InputStream input = photo.open(this, photo.geometry + "/scene.splat")) {
            JSONObject metadata = photo.metadata(this);
            int count = metadata.getInt("count");
            if (count <= 0 || count > RelayApi.SPLAT_LIMIT / 32) throw new IOException("invalid splat count");
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(count * 32);
            if (RelayApi.copy(input, buffer, count * 32) != count * 32) throw new IOException("short splat stream");
            uploadGeometry(photo.generation, metadata.getJSONObject("camera"), buffer.toByteArray(), false);
        }
    }

    private void uploadGeometry(long generation, JSONObject camera, byte[] bytes, boolean onlyIfMissing) throws Exception {
        int w = camera.getInt("width"), h = camera.getInt("height");
        float fx = (float) camera.getDouble("fx"), fy = (float) camera.getDouble("fy");
        float cx = (float) camera.getDouble("cx"), cy = (float) camera.getDouble("cy");
        if (!(w > 0 && h > 0 && fx > 0 && fy > 0 && Float.isFinite(fx) && Float.isFinite(fy)
                && Float.isFinite(cx) && Float.isFinite(cy))) throw new IOException("invalid scene camera");
        if (!closed && usesScene(generation)) submitSplats(generation, bytes, fx, fy, cx, cy, w, h, onlyIfMissing);
    }

    private void completeCapturedPhoto(PortalPhoto captured) {
        if (captured == null || captured.generation == recoveryGeneration || !needsActiveSplats(captured.generation)) return;
        recoveryGeneration = captured.generation;
        // Replacing an upload cancels the sender's unfinished reconstruction.
        // Finish the picked photo from its private original while the next offer decodes.
        reconstruction.execute(() -> {
            try {
                File original = new File(captured.image);
                File stored = original.getParentFile();
                if (stored != null && new File(stored, "scene.splat").isFile() && new File(stored, "scene.json").isFile()) {
                    try { readGeometry(captured.withGeometry(stored.getPath())); }
                    catch (Exception invalidCache) {
                        // The original still permits local reconstruction if the cached pair is incomplete.
                    }
                }
                if (closed || !needsActiveSplats(captured.generation)) return;
                DeviceDepth.Scene scene = DeviceDepth.reconstruct(this, original,
                        () -> closed || !needsActiveSplats(captured.generation));
                JSONObject metadata = new JSONObject(new String(scene.json, StandardCharsets.UTF_8));
                uploadGeometry(captured.generation, metadata.getJSONObject("camera"), scene.splat, true);
            } catch (Exception failure) {
                if (!closed && needsActiveSplats(captured.generation))
                    assetError(captured, "未能补全上一张照片的空间场景，现显示照片预览。");
            }
        });
    }

    private boolean current(PortalPhoto photo) { return !closed && wanted == photo.generation; }

    private void assetError(PortalPhoto scene, String message) {
        runOnUiThread(() -> {
            if (current(scene)) {
                app.sceneNote = message;
                app.changed();
            }
        });
    }

    private void phaseChanged() {
        if (closed || uploaded != wanted || wanted == 0) return;
        PortalApp.OpticalCapture capture = opticalAttempt == 0 ? null : app.opticalCapture(opticalAttempt);
        if (opticalAttempt != 0 && (capture == null || capture.photo == null || capture.photo.generation != wanted)) return;
        int phase = capture == null ? app.phase : capture.phase;
        float x = capture == null ? app.x : capture.x;
        float y = capture == null ? app.y : capture.y;
        float progress = capture == null ? app.progress : capture.progress;
        if (lastPhase == phase && lastX == x && lastY == y && lastProgress == progress) return;
        lastPhase = phase;
        lastX = x; lastY = y; lastProgress = progress;
        submitPhase(wanted, lastPhase, lastX, lastY, lastProgress);
    }

    // Native callbacks arrive on the OpenXR render thread.
    public void onXrGesture(long sceneId, String action, float x, float y, float progress) {
        runOnUiThread(() -> {
            if (closed) return;
            app.localGesture(sceneId, action, x, y, progress);
            if (replaced != null && replaced.generation == sceneId) completeCapturedPhoto(replaced);
        });
    }

    public void onXrError(String message) {
        returnXrError(message, false);
    }

    public void onSpatialCameraFallback(String message) {
        if (opticalAttempt != 0)
            OpticalCameraRoute.transfer(this, getIntent().getIntExtra(LibraryXrWindow.EXTRA, 0));
        returnXrError(message, true);
    }

    public void onNativeCameraSupport(boolean available) {
        OpticalCameraRoute.observed(this, available);
    }

    private void returnXrError(String message, boolean spatialCamera) {
        // Native code finishes the activity as soon as this callback returns.
        long attempt = opticalAttempt;
        setResult(RESULT_FIRST_USER, new Intent().putExtra("xrError", message).putExtra("opticalCapture", attempt != 0)
                .putExtra("spatialMlFallback", spatialCamera && attempt != 0));
        runOnUiThread(() -> {
            if (attempt != 0 && attempt == opticalAttempt) app.failOpticalCapture(attempt, message);
            else app.sceneNote = "空间模式未能启动。";
        });
    }

    public long opticalCaptureAttempt() { return closed ? 0 : opticalAttempt; }

    public int screenCameraAccess() {
        if (closed || !xrForeground || opticalAttempt == 0) return 0;
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED ? 1 : -1;
    }

    public long opticalPhotoReady(long attempt) {
        long id = uploaded;
        return !closed && attempt == opticalAttempt && id > attempt && wanted == id ? id : 0;
    }

    // The caller passes only the rectified, explicitly confirmed screen interior.
    public synchronized boolean onOpticalPhoto(long attempt, int width, int height, byte[] rgba) {
        if (screenCameraAccess() != 1 || attempt != opticalAttempt || acceptingCrop == attempt ||
                width <= 0 || height <= 0 || width > 1024 || height > 1024 || rgba == null ||
                rgba.length != width * height * 4) return false;
        acceptingCrop = attempt;
        try {
            decode.execute(() -> {
                try {
                    if (closed || attempt != opticalAttempt) return;
                    byte[] jpeg = OpticalPhotoEncoder.jpeg(width, height, rgba);
                    runOnUiThread(() -> {
                        if (closed || attempt != opticalAttempt) return;
                        if (screenCameraAccess() != 1) { opticalError(attempt, "取景已结束，未保存照片。"); return; }
                        app.importOpticalPhoto(attempt, jpeg, message -> {
                            if (message != null && !message.isEmpty()) opticalError(attempt, message);
                        });
                    });
                } catch (Exception failure) {
                    runOnUiThread(() -> opticalError(attempt, "裁好的屏幕照片未能保存，请重新拾取。"));
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            return false;
        }
    }

    private void opticalError(long attempt, String message) {
        if (closed || attempt != opticalAttempt) return;
        onXrError(message);
        finish();
    }

    public void onAlignmentHint(String message) {
        if (closed || message == null || message.equals(hintText)) return;
        hintText = message;
        if (message.isEmpty()) return;
        try {
            hints.execute(() -> {
                if (closed || !message.equals(hintText)) return;
                Bitmap bitmap = AlignmentGuide.render(message);
                try {
                    byte[] rgba = PortalPhoto.rgba(bitmap);
                    if (!closed && message.equals(hintText))
                        submitAlignmentHint(bitmap.getWidth(), bitmap.getHeight(), rgba);
                } finally { bitmap.recycle(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Native teardown may finish a frame after Activity.onDestroy.
        }
    }
}
