package io.github.boulea7.photoportal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.boulea7.photoportal.direct.DirectHost;
import io.github.boulea7.photoportal.direct.PhoneInvitationServer.Invitation;
import io.github.boulea7.photoportal.sender.PhoneAdvertisement;
import io.github.boulea7.photoportal.sender.PhonePhotoFrame;
import io.github.boulea7.photoportal.sender.SelectedPhoto;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Phone role for the shared APK. A selection is uploaded only to a headset the phone user approved. */
public final class PhoneSenderActivity extends Activity {
    private static final int PICK = 42;
    private static final int FOREGROUND = 0xffedf6f4, ACCENT = 0xffa2dcd9, BACKGROUND = 0xff10262b;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService photos = Executors.newSingleThreadExecutor(), network = Executors.newSingleThreadExecutor();
    private ConnectivityManager connectivity;
    private final ConnectivityManager.NetworkCallback networks = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network ignored) { refreshNetwork(); }
        @Override public void onLost(Network ignored) { refreshNetwork(); }
        @Override public void onLinkPropertiesChanged(Network ignored, LinkProperties links) { refreshNetwork(); }
    };

    private PhonePhotoFrame image;
    private TextView status, title, empty;
    private LinearLayout emptyGroup;
    private Button emptyPick, pick, share, next;
    private boolean visible, willing, picking, loading, showingAlignment, retryNeeded;
    private int photoVersion, radioVersion;
    private volatile int transferVersion;
    private DirectHost.LanLink link;
    private PhoneAdvertisement advertisement;
    private boolean registering, sending;
    private SelectedPhoto selected, sent;
    private Invitation target, asking;
    private AlertDialog consent;
    private String note = "手机与头显连同一 Wi-Fi。先选照片，再到头显里点手机名。";

    static boolean isPicoHeadset(Context context) {
        String brand = Build.BRAND.toLowerCase(Locale.ROOT), manufacturer = Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        if (brand.contains("pico") || manufacturer.contains("pico")) return true;
        PackageManager packages = context.getPackageManager();
        try {
            String owner = packages.getPermissionInfo("com.picovr.permission.SPATIAL_DATA", 0).packageName;
            // A phone companion app declaring a similarly named permission cannot supply the headset runtime.
            return (packages.getApplicationInfo(owner, 0).flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException absent) { return false; }
    }

    static boolean forwardIfPhone(Activity activity, Intent incoming) {
        boolean headset = incoming != null && incoming.getBooleanExtra("headset", false);
        int uiMode = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
        if (headset || isPicoHeadset(activity) || uiMode == Configuration.UI_MODE_TYPE_VR_HEADSET
                || activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_VR_HEADTRACKING)) return false;
        Intent sender = new Intent(activity, PhoneSenderActivity.class);
        Uri uri = sharedImage(incoming);
        if (uri != null) {
            sender.setAction(Intent.ACTION_VIEW).setDataAndType(uri, "image/*");
            sender.setClipData(ClipData.newRawUri("photo", uri));
            sender.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        // Route a new system share into the existing phone page when Android reuses its task.
        sender.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { activity.startActivity(sender); }
        catch (SecurityException missingGrant) {
            if (uri == null) throw missingGrant;
            // Some senders put a URI in EXTRA_STREAM without granting it. Open the picker page for recovery.
            sender.setAction(null).setDataAndType(null, null).setClipData(null);
            sender.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            sender.putExtra("unreadableShare", true);
            activity.startActivity(sender);
        }
        activity.finish();
        return true;
    }

    private static Uri sharedImage(Intent intent) {
        if (intent == null) return null;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            if (intent.getParcelableExtra(Intent.EXTRA_STREAM) instanceof Uri stream) uri = stream;
            ClipData clip = intent.getClipData();
            if (uri == null && clip != null && clip.getItemCount() == 1) uri = clip.getItemAt(0).getUri();
        }
        return uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) ? uri : null;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        layout();
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            NetworkRequest request = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build();
            try { connectivity.registerNetworkCallback(request, networks, main); }
            catch (RuntimeException unsupported) { connectivity = null; }
        }
        picking = state != null && state.getBoolean("picking");
        if (!picking) receive(getIntent());
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        receive(intent);
    }

    private void receive(Intent intent) {
        Uri uri = sharedImage(intent);
        if (uri != null) select(uri);
        else if (intent != null && intent.getBooleanExtra("unreadableShare", false)) {
            note = "发送方未提供这张照片的读取权限，请点「选择照片」。";
            render();
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("picking", picking);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        refreshNetwork();
    }

    @Override protected void onStop() {
        visible = false;
        // The system picker temporarily covers the phone page. Keep its approved peer for the returned choice.
        if (picking) suspendForPicker();
        else if (willing) endSharing();
        super.onStop();
    }

    @Override protected void onDestroy() {
        stopAdvertisement();
        if (connectivity != null) connectivity.unregisterNetworkCallback(networks);
        photos.shutdownNow();
        network.shutdownNow();
        super.onDestroy();
    }

    private void openPicker() {
        picking = true;
        suspendForPicker();
        try {
            startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PICK);
        } catch (ActivityNotFoundException noPhotoPicker) {
            try {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK);
            } catch (ActivityNotFoundException unavailable) {
                picking = false;
                note = "这台手机没有可用的选片器。可从系统相册将照片分享给拾景。";
                refreshNetwork();
                render();
            }
        }
    }

    private void suspendForPicker() {
        if (target != null && advertisement != null) {
            advertisement.suspendPhoto(true);
            advertisement.setDiscoverable(false);
        } else { stopAdvertisement(); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK) return;
        picking = false;
        if (result == RESULT_OK && data != null && data.getData() != null) select(data.getData());
        else refreshNetwork();
    }

    private void select(Uri uri) {
        int version = ++photoVersion;
        willing = true;
        loading = true;
        retryNeeded = false;
        sent = null;
        if (advertisement != null) advertisement.clearPhoto();
        note = "正在准备选中的照片…";
        render();
        refreshNetwork();
        photos.execute(() -> {
            try {
                SelectedPhoto photo = SelectedPhoto.read(getApplicationContext(), uri);
                main.post(() -> {
                    if (isDestroyed() || version != photoVersion) return;
                    loading = false;
                    selected = photo;
                    image.setImageBitmap(photo.preview);
                    if (target != null) note = "已连接 " + target.headsetName;
                    render();
                    sendIfReady();
                });
            } catch (IOException | RuntimeException unavailable) {
                main.post(() -> {
                    if (isDestroyed() || version != photoVersion) return;
                    loading = false;
                    selected = null;
                    image.setImageDrawable(null);
                    note = "无法打开这张照片，请重新选择。";
                    render();
                });
            }
        });
    }

    private void refreshNetwork() {
        if (!visible || !willing || picking || isDestroyed()) return;
        DirectHost.LanLink current;
        try {
            current = DirectHost.lanAddress(this);
        } catch (IOException | RuntimeException unavailable) {
            if (link != null) resetPeer();
            note = "请连接头显所在的 Wi-Fi，然后重试。";
            retryNeeded = true;
            render();
            return;
        }
        if (link != null && (!link.network.equals(current.network) || !link.address.equals(current.address))) resetPeer();
        link = current;
        if (advertisement != null) {
            advertisement.suspendPhoto(false);
            advertisement.setDiscoverable(true);
        }
        if (target != null) {
            sendIfReady();
            return;
        }
        if (advertisement != null || registering) return;
        int version = ++radioVersion;
        registering = true;
        retryNeeded = false;
        note = "正在让附近头显发现这台手机…";
        render();
        PhoneAdvertisement.Listener events = new PhoneAdvertisement.Listener() {
            @Override public void registered(String name) {
                main.post(() -> {
                    if (version != radioVersion || target != null || asking != null) return;
                    note = "在头显的「附近手机」点「" + name + "」，然后在手机上允许连接。";
                    render();
                });
            }
            @Override public void registrationFailed() { main.post(() -> discoveryFailed(version)); }
            @Override public void requested(Invitation offer) { main.post(() -> ask(version, offer)); }
            @Override public void finished(Invitation offer, int status) { main.post(() -> decided(version, offer, status)); }
            @Override public void received(Invitation offer, String revision) {
                main.post(() -> {
                    if (version != radioVersion || target != offer || selected == null || !revision.equals(Integer.toString(photoVersion))) return;
                    sent = selected;
                    note = "「" + offer.headsetName + "」已收到照片。点「查看照片」开始对齐。";
                    render();
                });
            }
            @Override public void disconnected(Invitation offer) {
                main.post(() -> {
                    if (version != radioVersion || target != offer) return;
                    transferVersion++;
                    sending = false;
                    target = null;
                    sent = null;
                    retryNeeded = false;
                    note = "头显已断开，可在附近重新选择这台手机。";
                    if (advertisement != null && visible && !picking) advertisement.setDiscoverable(true);
                    render();
                });
            }
        };
        network.execute(() -> {
            try {
                PhoneAdvertisement radio = new PhoneAdvertisement(this, current, events);
                main.post(() -> {
                    if (version != radioVersion) { radio.close(); return; }
                    advertisement = radio;
                    registering = false;
                    if (target != null) sendIfReady();
                });
            } catch (IOException | RuntimeException unavailable) { main.post(() -> discoveryFailed(version)); }
        });
    }

    private void discoveryFailed(int version) {
        if (version != radioVersion) return;
        if (target != null) return;
        stopAdvertisement();
        retryNeeded = true;
        note = "附近发现没有开启。请检查 Wi-Fi 并重试。";
        render();
    }

    private void stopAdvertisement() {
        radioVersion++;
        registering = false;
        if (asking != null) asking.decline();
        dismissConsent();
        if (advertisement != null) advertisement.close();
        advertisement = null;
    }

    private void ask(int version, Invitation offer) {
        if (version != radioVersion || !visible || picking || !willing) { offer.decline(); return; }
        dismissConsent();
        asking = offer;
        String authority = Uri.parse(offer.origin).getAuthority();
        String message = target == null ? "连接后，你在此页选择的照片会发给这台头显，直到结束共享。"
                : "允许后，将结束与「" + target.headsetName + "」的连接，并把当前选中的照片发给这台头显。";
        consent = new AlertDialog.Builder(this).setTitle("允许「" + offer.headsetName + "」连接？")
                .setMessage(message)
                .setPositiveButton("允许连接", (dialog, which) -> offer.allow())
                .setNegativeButton("拒绝", (dialog, which) -> offer.decline())
                .setNeutralButton("连接详情", null)
                .setOnCancelListener(dialog -> offer.decline()).show();
        consent.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            consent.setMessage(message + "\n\n请求来源  " + authority);
            view.setVisibility(View.GONE);
        });
    }

    private void dismissConsent() {
        asking = null;
        if (consent != null) consent.dismiss();
        consent = null;
    }

    private void decided(int version, Invitation offer, int statusCode) {
        if (version != radioVersion || asking != offer) return;
        dismissConsent();
        if (statusCode == 200 && visible && willing && !picking) {
            // The acceptance has already been written to the headset. It can now receive the selected photo.
            transferVersion++;
            sending = false;
            retryNeeded = false;
            target = offer;
            sent = null;
            note = "已连接「" + offer.headsetName + "」。点「选择照片」发给头显。";
            sendIfReady();
        } else if (target == null) {
            note = statusCode == 408 ? "连接请求已过期，可以在头显里重新选择手机。" : "本次连接已结束，正在等待头显。";
        }
        render();
    }

    private void resetPeer() {
        stopAdvertisement();
        transferVersion++;
        sending = false;
        target = null;
        sent = null;
        link = null;
    }

    private void endSharing() {
        willing = false;
        showingAlignment = false;
        retryNeeded = false;
        resetPeer();
        note = "共享已结束。";
        render();
    }

    private void sendIfReady() {
        if (!visible || !willing || picking || loading || sending || retryNeeded || target == null || selected == null || sent == selected) return;
        SelectedPhoto photo = selected;
        Invitation peer = target;
        if (peer.pull) {
            if (advertisement == null) return;
            advertisement.publish(Integer.toString(photoVersion), photo);
            note = "正在等待「" + peer.headsetName + "」收取照片…";
            render();
            return;
        }
        Network approvedNetwork = link.network;
        int version = ++transferVersion;
        sending = true;
        note = "正在发送到「" + peer.headsetName + "」…";
        render();
        network.execute(() -> {
            if (version != transferVersion) return;
            try {
                JSONObject receipt = RelayApi.upload(approvedNetwork, peer.origin, peer.id, peer.phoneToken, photo.mime, photo.bytes);
                receipt.getJSONObject("state").getJSONObject("photo").getString("id");
                main.post(() -> {
                    if (version != transferVersion) return;
                    sending = false;
                    sent = photo;
                    note = "「" + peer.headsetName + "」已收到照片。点「查看照片」开始对齐。";
                    render();
                    sendIfReady();
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (version != transferVersion) return;
                    sending = false;
                    if (failure instanceof RelayApi.StatusException http && (http.status == 401 || http.status == 403
                            || http.status == 404 || http.status == 410)) {
                        resetPeer();
                        refreshNetwork();
                        note = "连接已结束，请在头显里重新选择这台手机。";
                    } else if (selected == photo) {
                        note = "头显尚未确认收件，可以重试。";
                        retryNeeded = true;
                    } else { sendIfReady(); }
                    render();
                });
            }
        });
    }

    private void layout() {
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        getWindow().getDecorView().setSystemUiVisibility(getWindow().getDecorView().getSystemUiVisibility()
                & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BACKGROUND);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), 0, dp(12), 0);
        title = label("投送到头显", 21, FOREGROUND);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        next = button("连接步骤", false);
        next.setOnClickListener(v -> nextAction());
        header.addView(next);
        page.addView(header, new LinearLayout.LayoutParams(-1, dp(58)));
        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(Color.BLACK);
        page.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        image = new PhonePhotoFrame(this);
        image.setContentDescription("选中的照片");
        stage.addView(image, new FrameLayout.LayoutParams(-1, -1));
        emptyGroup = new LinearLayout(this);
        emptyGroup.setOrientation(LinearLayout.VERTICAL);
        emptyGroup.setGravity(Gravity.CENTER);
        empty = label("选择想放进空间的照片", 18, FOREGROUND);
        empty.setPadding(0, 0, 0, dp(12));
        emptyGroup.addView(empty);
        emptyPick = button("选择照片", true);
        emptyPick.setOnClickListener(v -> openPicker());
        emptyGroup.addView(emptyPick);
        stage.addView(emptyGroup, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12), dp(5), dp(12), dp(5));
        page.addView(controls);
        status = label("", 15, FOREGROUND);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        // Reserve the same space for short receipts, two-line instructions and viewer controls.
        status.setLines(2);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(dp(4), 0, dp(4), 0);
        // Chinese fallback glyphs can otherwise change TextView's measured height even with a fixed line count.
        int statusHeight = Math.max(dp(46), Math.round(status.getTextSize() * 3.3f));
        controls.addView(status, new LinearLayout.LayoutParams(-1, statusHeight));
        LinearLayout actions = new LinearLayout(this);
        controls.addView(actions, new LinearLayout.LayoutParams(-1, dp(52)));
        pick = button("更换照片", true);
        pick.setOnClickListener(v -> openPicker());
        actions.addView(pick, new LinearLayout.LayoutParams(0, -2, 1));
        share = button("允许附近头显发现", false);
        share.setOnClickListener(v -> {
            if (willing) endSharing();
            else { willing = true; refreshNetwork(); }
        });
        actions.addView(share, new LinearLayout.LayoutParams(0, -2, 1.4f));
        setContentView(page);
    }

    private void nextAction() {
        if (retryNeeded) {
            retryNeeded = false;
            refreshNetwork();
        } else if (selected != null && target != null) {
            showingAlignment = !showingAlignment;
            render();
        } else {
            new AlertDialog.Builder(this).setTitle("连接步骤").setMessage("1  手机与头显连同一 Wi-Fi。\n\n"
                    + "2  在手机选一张照片，或点「允许附近头显发现」。\n\n"
                    + "3  在头显里点手机名称，再回到手机点「允许连接」。").setPositiveButton("返回", null).show();
        }
    }

    private TextView label(String text, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        return view;
    }

    private Button button(String text, boolean primary) {
        Button result = new Button(this);
        result.setText(text);
        result.setAllCaps(false);
        result.setTextColor(primary ? BACKGROUND : FOREGROUND);
        result.setBackgroundTintList(ColorStateList.valueOf(primary ? ACCENT : 0xff305054));
        return result;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private void render() {
        boolean canView = target != null && selected != null;
        if (!canView) showingAlignment = false;
        title.setText(showingAlignment ? "照片对齐" : "投送到头显");
        status.setText(showingAlignment && sent == selected && !retryNeeded ? "头显已收到照片。请依次捏相框的数字角标。\n1 左上　2 右上　3 右下" : note);
        image.setMarked(canView);
        image.setContentDescription(canView ? "照片相框。1 左上，2 右上，3 右下" : "选中的照片");
        emptyGroup.setVisibility(selected == null ? View.VISIBLE : View.GONE);
        empty.setText(loading ? "正在打开照片…" : "选择想放进空间的照片");
        emptyPick.setEnabled(!loading);
        pick.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        share.setText(willing ? "结束共享" : "允许附近头显发现");
        next.setText(retryNeeded ? "重试" : showingAlignment ? "退出查看" : canView ? "查看照片" : "连接步骤");
        if (willing) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
