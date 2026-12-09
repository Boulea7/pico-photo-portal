package io.github.boulea7.photoportal;

import android.app.NativeActivity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextPaint;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PortalXrActivity extends NativeActivity {
    static { System.loadLibrary("photoportal"); }
    private static native void submitPhoto(long sceneId, int width, int height, byte[] rgba);
    private static native void clearPhoto(long sceneId);
    private static native void setPhysicalSource(long sceneId, boolean physical);
    private static native void submitSplats(long sceneId, byte[] bytes, float fx, float fy, float cx, float cy, int width, int height);
    private static native void submitPhase(long sceneId, int phase, float x, float y, float progress);
    private static native void resetPhoneAlignment();
    private static native void submitAlignmentHint(int w, int h, byte[] rgba);

    private final ExecutorService decode = Executors.newSingleThreadExecutor();
    private final ExecutorService hints = Executors.newSingleThreadExecutor();
    private final PortalApp.Listener changes = this::synchronize;
    private PortalApp app;
    private volatile long wanted, uploaded;
    private volatile boolean closed;
    private volatile boolean roomDepthPermitted;
    private volatile String hintText;
    private String geometry;
    private int lastPhase = -1;
    private float lastX, lastY, lastProgress;

    @Override protected void onCreate(Bundle savedInstanceState) {
        app = (PortalApp) getApplication();
        super.onCreate(savedInstanceState);
        if (getIntent().getBooleanExtra("align", false)) resetPhoneAlignment();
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
        roomDepthPermitted = app.useRoomDepth && checkSelfPermission(PortalApp.ROOM_PERMISSION) == PackageManager.PERMISSION_GRANTED;
        super.onResume();
    }

    @Override protected void onPause() {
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
        decode.shutdownNow();
        hints.shutdownNow();
        super.onDestroy();
    }

    private void synchronize() {
        PortalPhoto photo = app.photo;
        if (closed) return;
        if (photo == null) {
            if (app.emptyGeneration != 0 && wanted != app.emptyGeneration) {
                wanted = app.emptyGeneration;
                clearPhoto(wanted);
            }
            return;
        }
        if (wanted != photo.generation) {
            wanted = photo.generation;
            setPhysicalSource(wanted, photo.remoteId != null);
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
        if (photo.geometry != null && !photo.geometry.equals(geometry)) {
            geometry = photo.geometry;
            decode.execute(() -> {
                if (!current(photo)) return;
                try (InputStream input = photo.open(this, photo.geometry + "/scene.splat")) {
                    JSONObject metadata = photo.metadata(this);
                    JSONObject camera = metadata.getJSONObject("camera");
                    int count = metadata.getInt("count");
                    if (count <= 0 || count > RelayApi.SPLAT_LIMIT / 32) throw new IOException("invalid splat count");
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream(count * 32);
                    if (RelayApi.copy(input, buffer, count * 32) != count * 32) throw new IOException("short splat stream");
                    int w = camera.getInt("width"), h = camera.getInt("height");
                    float fx = (float) camera.getDouble("fx"), fy = (float) camera.getDouble("fy");
                    float cx = (float) camera.getDouble("cx"), cy = (float) camera.getDouble("cy");
                    if (!(w > 0 && h > 0 && fx > 0 && fy > 0 && Float.isFinite(fx) && Float.isFinite(fy)
                            && Float.isFinite(cx) && Float.isFinite(cy))) throw new IOException("invalid scene camera");
                    if (current(photo)) submitSplats(photo.generation, buffer.toByteArray(), fx, fy, cx, cy, w, h);
                } catch (Exception failure) { assetError(photo, "高斯场景读取失败，现显示照片预览。"); }
            });
        }
        phaseChanged();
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
        if (lastPhase == app.phase && lastX == app.x && lastY == app.y && lastProgress == app.progress) return;
        lastPhase = app.phase;
        lastX = app.x; lastY = app.y; lastProgress = app.progress;
        submitPhase(wanted, lastPhase, lastX, lastY, lastProgress);
    }

    // Native callbacks arrive on the OpenXR render thread.
    public void onXrGesture(long sceneId, String action, float x, float y, float progress) {
        runOnUiThread(() -> { if (!closed) app.localGesture(sceneId, action, x, y, progress); });
    }

    public void onXrError(String message) {
        runOnUiThread(() -> {
            app.sceneNote = "空间模式未能启动。";
            setResult(RESULT_FIRST_USER, new Intent().putExtra("xrError", message));
        });
    }

    public void onAlignmentHint(String message) {
        if (closed || message == null || message.equals(hintText)) return;
        hintText = message;
        if (message.isEmpty()) return;
        try {
            hints.execute(() -> {
                if (closed || !message.equals(hintText)) return;
                int width = 1100, height = 100;
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                try {
                    Canvas canvas = new Canvas(bitmap);
                    Paint back = new Paint(Paint.ANTI_ALIAS_FLAG);
                    back.setColor(0xdc132d32);
                    canvas.drawRoundRect(new RectF(2, 4, width - 2, height - 4), 24, 24, back);
                    TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                    text.setColor(0xfff5fffc);
                    text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                    text.setTextSize(37);
                    if (text.measureText(message) > width - 64) text.setTextSize(29);
                    text.setTextAlign(Paint.Align.CENTER);
                    String line = TextUtils.ellipsize(message, text, width - 56, TextUtils.TruncateAt.END).toString();
                    canvas.drawText(line, width / 2f, height / 2f - (text.ascent() + text.descent()) / 2f, text);
                    if (!closed && message.equals(hintText)) submitAlignmentHint(width, height, PortalPhoto.rgba(bitmap));
                } finally { bitmap.recycle(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Native teardown may finish a frame after Activity.onDestroy.
        }
    }
}
