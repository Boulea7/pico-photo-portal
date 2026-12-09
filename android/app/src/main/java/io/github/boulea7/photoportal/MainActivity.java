package io.github.boulea7.photoportal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int OPEN_IMAGE = 31, OPEN_XR = 32, PERMISSIONS = 33, ROOM_PERMISSION = 34;
    private static final int PAPER = 0xffeaf5f2, INK = 0xff10282b, LIGHT = 0xffa5c8c6, TEAL = 0xffa7e3d9;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT, FILL = ViewGroup.LayoutParams.MATCH_PARENT;
    private PortalApp app;
    private final PortalApp.Listener changes = this::refresh;
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private ArrayAdapter<String> relayOptions;
    private RelayDiscovery discovery;
    private TextView title, mode, sceneStatus, connectionStatus, endpoint, pairCode;
    private CheckBox roomDepth;
    private TextView depthStatus;
    private Button xr, handset, sound, direct, relay, reconstruct, replay;
    private LinearLayout library, connection, pairBox, sampleRow;
    private ImageView image, qr;
    private long showing = -1;
    private int layoutGeneration;
    private boolean align, entering;
    private RelayApi.Session showingQr;
    private Bitmap qrBitmap;
    private final List<View> sampleTiles = new ArrayList<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        app = (PortalApp) getApplication();
        discovery = new RelayDiscovery(this, () -> runOnUiThread(this::refreshRelayOptions));
        build();
        acceptShare(getIntent());
    }

    @Override protected void onStart() {
        super.onStart();
        app.attach(changes);
        discovery.start();
    }

    @Override protected void onStop() {
        discovery.stop();
        app.detach(changes);
        super.onStop();
    }

    @Override protected void onDestroy() {
        images.shutdownNow();
        if (isFinishing() && (app.direct || app.connecting)) app.disconnect();
        super.onDestroy();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) app.audio.unlock();
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptShare(intent);
    }

    private void acceptShare(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) uri = intent.getData();
        if (Intent.ACTION_SEND.equals(intent.getAction()) && intent.getType() != null && intent.getType().startsWith("image/")) {
            Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream instanceof Uri photo) uri = photo;
            else if (intent.getClipData() != null && intent.getClipData().getItemCount() > 0)
                uri = intent.getClipData().getItemAt(0).getUri();
        }
        if (uri != null && "content".equals(uri.getScheme())) app.importImage(uri);
        setIntent(new Intent(this, MainActivity.class));
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        build();
        refresh();
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private LinearLayout.LayoutParams box(int width, int height) {
        return new LinearLayout.LayoutParams(width < 0 ? width : dp(width), height < 0 ? height : dp(height));
    }
    private void pad(View view, int h, int v) { view.setPadding(dp(h), dp(v), dp(h), dp(v)); }
    private void space(LinearLayout parent, int dp) {
        View blank = new View(this);
        parent.addView(blank, parent.getOrientation() == LinearLayout.VERTICAL ? box(1, dp) : box(dp, 1));
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private GradientDrawable shape(int color, int corners, int outline) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(corners));
        if (outline != 0) drawable.setStroke(dp(1), outline);
        return drawable;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button value = new Button(this);
        value.setAllCaps(false);
        value.setText(label);
        value.setTextSize(16);
        value.setTextColor(primary ? INK : PAPER);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        value.setGravity(Gravity.CENTER);
        value.setMinHeight(dp(52));
        value.setMinimumHeight(dp(52));
        value.setMinWidth(dp(48));
        value.setMinimumWidth(dp(48));
        pad(value, 15, 7);
        StateListDrawable face = new StateListDrawable();
        face.addState(new int[]{android.R.attr.state_focused}, shape(primary ? 0xffccfaf2 : 0xff34545a, 14, PAPER));
        face.addState(new int[]{}, shape(primary ? TEAL : 0xff23444a, 14, primary ? 0 : 0xff48686c));
        value.setBackground(new RippleDrawable(ColorStateList.valueOf(0x55b4ebdc), face, null));
        value.setOnClickListener(v -> { app.audio.unlock(); action.run(); });
        return value;
    }

    private void build() {
        final int layout = ++layoutGeneration;
        showing = -1;
        showingQr = null;
        sampleTiles.clear();
        boolean wide = getResources().getConfiguration().screenWidthDp >= 760;
        ScrollView scroll = new ScrollView(this);
        if (Build.VERSION.SDK_INT >= 30) scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        scroll.setBackgroundColor(INK);
        scroll.setFillViewport(true);
        LinearLayout root = column();
        pad(root, wide ? 32 : 18, wide ? 23 : 18);
        scroll.addView(root);
        LinearLayout header = row();
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.portal_icon);
        header.addView(mark, box(44, 44));
        space(header, 12);
        TextView brand = text("拾景", 28, PAPER);
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(brand);
        space(header, 10);
        header.addView(text("Photo Portal", 16, LIGHT), new LinearLayout.LayoutParams(0, WRAP, 1));
        sound = button("", false, () -> app.setMuted(!app.muted));
        header.addView(sound, box(WRAP, 48));
        root.addView(header);
        space(root, 20);
        LinearLayout content = wide ? row() : column();
        content.setGravity(Gravity.TOP);
        root.addView(content, box(FILL, WRAP));
        library = column();
        content.addView(library, wide ? new LinearLayout.LayoutParams(0, WRAP, 1.68f) : box(FILL, WRAP));

        FrameLayout hero = new FrameLayout(this);
        hero.setBackground(shape(0xff27474b, 20, 0));
        hero.setClipToOutline(true);
        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        hero.addView(image, new FrameLayout.LayoutParams(FILL, FILL));
        View shade = new View(this);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00102627, 0x00102627, 0xcb0a1c22}));
        hero.addView(shade, new FrameLayout.LayoutParams(FILL, FILL));
        LinearLayout caption = column();
        pad(caption, 22, 19);
        mode = text("", 14, 0xffcbede5);
        title = text("", wide ? 34 : 29, Color.WHITE);
        title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        caption.addView(mode);
        space(caption, 4);
        caption.addView(title);
        hero.addView(caption, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.BOTTOM));
        library.addView(hero, box(FILL, wide ? 260 : 198));
        space(library, 11);
        sampleRow = row();
        library.addView(sampleRow, box(FILL, WRAP));
        int index = 0;
        for (PortalPhoto sample : app.catalog) {
            if (index++ > 0) space(sampleRow, 7);
            LinearLayout tile = column();
            tile.setGravity(Gravity.CENTER);
            tile.setFocusable(true);
            tile.setClickable(true);
            tile.setContentDescription("选择" + sample.title);
            tile.setOnClickListener(v -> { app.audio.unlock(); app.select(sample); });
            StateListDrawable tileFace = new StateListDrawable();
            tileFace.addState(new int[]{android.R.attr.state_focused}, shape(0xff41656a, 9, PAPER));
            tileFace.addState(new int[]{android.R.attr.state_selected}, shape(0xff41676a, 9, TEAL));
            tileFace.addState(new int[]{}, shape(0xff19383d, 9, 0));
            tile.setBackground(tileFace);
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(shape(0xff355456, 7, 0));
            thumb.setClipToOutline(true);
            tile.addView(thumb, box(FILL, wide ? 44 : 37));
            TextView name = text(sample.title, 12, PAPER);
            name.setGravity(Gravity.CENTER);
            name.setSingleLine();
            tile.addView(name, box(FILL, 27));
            pad(tile, 3, 3);
            sampleTiles.add(tile);
            sampleRow.addView(tile, new LinearLayout.LayoutParams(0, WRAP, 1));
            images.execute(() -> {
                try {
                    Bitmap bitmap = sample.decode(this, 208);
                    runOnUiThread(() -> { if (layoutGeneration == layout && !isDestroyed()) thumb.setImageBitmap(bitmap); });
                } catch (Exception ignored) {}
            });
        }
        space(library, 14);
        LinearLayout launch = row();
        xr = button("进入空间", true, () -> immersive(false));
        launch.addView(xr, new LinearLayout.LayoutParams(0, dp(52), 1));
        space(launch, 9);
        Button pick = button("从相册导入", false, this::openImage);
        launch.addView(pick, new LinearLayout.LayoutParams(0, dp(52), 1));
        library.addView(launch);
        space(library, 10);
        sceneStatus = text("", 15, LIGHT);
        sceneStatus.setLineSpacing(dp(2), 1f);
        library.addView(sceneStatus, box(FILL, WRAP));
        reconstruct = button("生成空间场景", false, app::requestReconstruction);
        library.addView(reconstruct, box(FILL, WRAP));
        replay = button("再次拾取", false, () -> {
            if (app.photo != null) app.localGesture(app.photo.generation, "replay", .5f, .5f, 0);
        });
        library.addView(replay, box(FILL, WRAP));

        space(content, wide ? 24 : 22);
        connection = column();
        pad(connection, 18, 18);
        connection.setBackground(shape(0xff19383e, 20, 0xff36575a));
        content.addView(connection, wide ? new LinearLayout.LayoutParams(0, WRAP, 1) : box(FILL, WRAP));
        TextView heading = text("连接手机", 23, PAPER);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        connection.addView(heading);
        space(connection, 8);
        connectionStatus = text("", 15, LIGHT);
        connection.addView(connectionStatus, box(FILL, WRAP));
        space(connection, 12);
        pairBox = column();
        pairBox.setGravity(Gravity.CENTER_HORIZONTAL);
        endpoint = text("", 17, PAPER);
        endpoint.setGravity(Gravity.CENTER);
        endpoint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pairBox.addView(endpoint, box(FILL, WRAP));
        space(pairBox, 7);
        pairCode = text("", 25, TEAL);
        pairCode.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairCode.setLetterSpacing(.06f);
        pairBox.addView(pairCode, box(WRAP, WRAP));
        space(pairBox, 9);
        qr = new ImageView(this);
        qr.setContentDescription("放大手机配对二维码");
        qr.setFocusable(true);
        qr.setOnClickListener(v -> showQr());
        pairBox.addView(qr, box(124, 124));
        space(pairBox, 4);
        pairBox.addView(text("投屏时可用手机扫码", 12, LIGHT));
        space(pairBox, 10);
        connection.addView(pairBox, box(FILL, WRAP));
        direct = button("手机直连此头显", true, () -> {
            if (app.session != null) app.disconnect(); else app.connect("", true);
        });
        connection.addView(direct, box(FILL, WRAP));
        space(connection, 7);
        relay = button("连接局域网中继", false, this::selectRelay);
        connection.addView(relay, box(FILL, WRAP));
        space(connection, 13);
        handset = button("对齐手中手机", false, () -> immersive(true));
        connection.addView(handset, box(FILL, WRAP));
        space(connection, 6);
        connection.addView(text("左手托住手机，右手依次捏住黑底显示区的左上、右上、右下角。", 13, LIGHT), box(FILL, WRAP));
        roomDepth = null;
        if (hasPermissionDefinition(PortalApp.ROOM_PERMISSION)) {
            space(connection, 8);
            roomDepth = new CheckBox(this);
            roomDepth.setText("使用房间深度遮挡");
            roomDepth.setTextColor(PAPER);
            roomDepth.setTextSize(15);
            roomDepth.setMinHeight(dp(48));
            roomDepth.setOnClickListener(v -> {
                boolean enabled = roomDepth.isChecked();
                if (enabled && checkSelfPermission(PortalApp.ROOM_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{PortalApp.ROOM_PERMISSION}, ROOM_PERMISSION);
                else app.useRoomDepth(enabled);
            });
            connection.addView(roomDepth, box(FILL, WRAP));
            depthStatus = text("", 13, LIGHT);
            connection.addView(depthStatus, box(FILL, WRAP));
        }
        setContentView(scroll);
    }

    private void refresh() {
        PortalPhoto current = app.photo;
        sound.setText(app.muted ? "开启声音" : "静音");
        if (roomDepth != null) {
            roomDepth.setChecked(app.useRoomDepth);
            depthStatus.setText(app.roomDepthStatus);
            depthStatus.setVisibility(app.useRoomDepth && !app.roomDepthStatus.isEmpty() ? View.VISIBLE : View.GONE);
        }
        xr.setEnabled(current != null && !entering);
        handset.setEnabled(current != null && !entering);
        String defaultTip = "进入空间后，右手捏取照片，伸手松开放置。";
        if (current == null) {
            showing = -1;
            title.setText("选择一张照片");
            mode.setText("");
            image.setImageDrawable(null);
        } else {
            title.setText(current.title);
            mode.setText(current.geometry == null ? "照片预览" : "高斯场景");
            if (showing != current.generation) {
                showing = current.generation;
                ImageView target = image;
                images.execute(() -> {
                    try {
                        Bitmap bitmap = current.decode(this, 1100);
                        runOnUiThread(() -> {
                            if (!isDestroyed() && showing == current.generation && image == target) target.setImageBitmap(bitmap);
                        });
                    } catch (Exception ignored) {}
                });
            }
        }
        for (int i = 0; i < sampleTiles.size(); i++) {
            boolean selected = current != null && current.asset && current.id.equals(app.catalog.get(i).id);
            View tile = sampleTiles.get(i);
            tile.setSelected(selected);
        }
        String note = app.sceneNote;
        sceneStatus.setText(note.isEmpty() ? defaultTip : note);
        reconstruct.setVisibility(current != null && current.geometry == null && !note.contains("正在") ? View.VISIBLE : View.GONE);
        reconstruct.setText(app.session != null && !app.direct ? "在中继重建" : "在头显重建");
        replay.setVisibility(current != null && app.phase == 2 ? View.VISIBLE : View.GONE);
        RelayApi.Session session = app.session;
        connectionStatus.setText(app.connectionNote);
        direct.setEnabled(!app.connecting);
        relay.setEnabled(!app.connecting);
        direct.setText(session != null ? "断开连接" : "手机直连此头显");
        pairBox.setVisibility(session == null ? View.GONE : View.VISIBLE);
        relay.setVisibility(session == null ? View.VISIBLE : View.GONE);
        if (session != showingQr) {
            showingQr = session;
            qrBitmap = null;
            qr.setImageDrawable(null);
            if (session != null) {
                pairCode.setText(session.pairCode);
                endpoint.setText(session.origin + "/phone/");
                images.execute(() -> {
                    try {
                        Bitmap value = qrCode(session.phoneUrl());
                        runOnUiThread(() -> {
                            if (!isDestroyed() && showingQr == session) {
                                qrBitmap = value;
                                qr.setImageBitmap(value);
                            }
                        });
                    } catch (Exception ignored) {}
                });
            }
        }
    }

    private static Bitmap qrCode(String value) throws Exception {
        int side = 496;
        BitMatrix matrix = new MultiFormatWriter().encode(value, BarcodeFormat.QR_CODE, side, side,
                Collections.singletonMap(EncodeHintType.MARGIN, 4));
        int[] pixels = new int[side * side];
        for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) pixels[y * side + x] = matrix.get(x, y) ? 0xff102829 : Color.WHITE;
        return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888);
    }

    private void showQr() {
        if (qrBitmap == null) return;
        ImageView large = new ImageView(this);
        large.setPadding(dp(16), dp(16), dp(16), dp(16));
        large.setImageBitmap(qrBitmap);
        large.setAdjustViewBounds(true);
        new AlertDialog.Builder(this).setTitle("用手机相机扫描").setView(large).setPositiveButton("完成", null).show();
    }

    private void selectRelay() {
        if (nearbyRelays().isEmpty()) { manualRelay(); return; }
        ArrayAdapter<String> choices = new ArrayAdapter<>(this, android.R.layout.select_dialog_item);
        relayOptions = choices;
        refreshRelayOptions();
        AlertDialog picker = new AlertDialog.Builder(this).setTitle("局域网中的中继")
                .setAdapter(choices, (dialog, index) -> {
                    String address = choices.getItem(index);
                    if ("输入其他地址".equals(address)) manualRelay();
                    else if (address != null && nearbyRelays().contains(address)) app.connect(address, false);
                }).setNegativeButton("取消", null).create();
        picker.setOnDismissListener(d -> { if (relayOptions == choices) relayOptions = null; });
        picker.show();
    }

    private Set<String> nearbyRelays() {
        Set<String> result = discovery.addresses();
        if (app.direct && app.session != null) result.remove(app.session.origin);
        return result;
    }

    private void refreshRelayOptions() {
        if (relayOptions == null) return;
        relayOptions.setNotifyOnChange(false);
        relayOptions.clear();
        relayOptions.addAll(nearbyRelays());
        relayOptions.add("输入其他地址");
        relayOptions.notifyDataSetChanged();
    }

    private void manualRelay() {
        EditText entry = new EditText(this);
        entry.setSingleLine();
        entry.setHint("http://192.168.1.10:8787");
        entry.setText(app.lastOrigin());
        entry.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        LinearLayout holder = column();
        pad(holder, 20, 8);
        holder.addView(entry);
        new AlertDialog.Builder(this).setTitle("连接局域网中继").setView(holder)
                .setPositiveButton("连接", (dialog, which) -> app.connect(entry.getText().toString(), false))
                .setNegativeButton("取消", null).show();
    }

    private void openImage() {
        Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
        try { startActivityForResult(choose, OPEN_IMAGE); }
        catch (android.content.ActivityNotFoundException e) {
            app.sceneNote = "此设备没有可用的相册，请从手机投送照片。";
            app.changed();
        }
    }

    private void immersive(boolean alignPhone) {
        if (entering || app.photo == null) return;
        entering = true;
        align = alignPhone;
        List<String> missing = new ArrayList<>();
        List<String> permissions = new ArrayList<>(Arrays.asList("com.picovr.permission.HAND_TRACKING", "com.picovr.permission.EYE_TRACKING"));
        if (app.useRoomDepth) permissions.add(PortalApp.ROOM_PERMISSION);
        for (String permission : permissions) {
            if (hasPermissionDefinition(permission) && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        refresh();
        if (missing.isEmpty()) launchSpace();
        else requestPermissions(missing.toArray(new String[0]), PERMISSIONS);
    }

    private boolean hasPermissionDefinition(String permission) {
        try { getPackageManager().getPermissionInfo(permission, 0); return true; }
        catch (PackageManager.NameNotFoundException absent) { return false; }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == PERMISSIONS || request == ROOM_PERMISSION) {
            for (int i = 0; i < permissions.length && i < results.length; i++) {
                if (PortalApp.ROOM_PERMISSION.equals(permissions[i])) app.useRoomDepth(results[i] == PackageManager.PERMISSION_GRANTED);
            }
        }
        if (request == PERMISSIONS) launchSpace();
    }

    private void launchSpace() {
        startActivityForResult(new Intent(this, PortalXrActivity.class).putExtra("align", align), OPEN_XR);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == OPEN_IMAGE && result == RESULT_OK && data != null && data.getData() != null
                && "content".equals(data.getData().getScheme())) {
            app.importImage(data.getData());
        }
        if (request == OPEN_XR) {
            entering = false;
            String error = data == null ? null : data.getStringExtra("xrError");
            if (error != null) {
                new AlertDialog.Builder(this).setTitle("无法进入双目空间")
                        .setMessage("可继续使用照片面板。设备返回 " + error).setPositiveButton("返回照片", null).show();
            }
            refresh();
        }
    }
}
