package io.github.boulea7.photoportal;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in device check for the nearby sender fixture. It uses normal discovery, invitation
 * and reconstruction. It never selects a personal phone or requires simulated hand input.
 */
public final class NearbyPhoneProbe extends Instrumentation {
    private String fixtureName;
    private String expectedHash;
    private int browserPort;
    private String relayPage;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        fixtureName = args == null ? "" : args.getString("fixture", "");
        expectedHash = args == null ? "" : args.getString("sha256", "");
        relayPage = args == null ? "" : args.getString("relayPage", "");
        try { browserPort = Integer.parseInt(args == null ? "" : args.getString("browserPort", "")); }
        catch (NumberFormatException ignored) { browserPort = 0; }
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        boolean ownedBrowser = fixtureName.matches("网页手机 [0-9A-F]{6}") && browserPort > 0 && browserPort <= 65535;
        if (!(fixtureName.matches("Portal QA [0-9a-f]{8}") || ownedBrowser) || !expectedHash.matches("[0-9a-f]{64}")) {
            report.putString("error", "Supply a test fixture or an operator-owned browser name and port, and its public image hash.");
            finish(Activity.RESULT_CANCELED, report);
            return;
        }
        PortalApp app = (PortalApp) getTargetContext().getApplicationContext();
        PortalApp.Listener listener = () -> {};
        RelayDiscovery relays = new RelayDiscovery(app, () -> {});
        boolean attached = false;
        int result = Activity.RESULT_CANCELED;
        try {
            AtomicReference<Boolean> occupied = new AtomicReference<>();
            runOnMainSync(() -> occupied.set(app.phonePending || app.session != null && !app.direct
                    || app.photo != null && app.photo.remoteId != null));
            if (occupied.get()) throw new IllegalStateException("Finish the active phone or relay session before running this check.");
            runOnMainSync(() -> { app.attach(listener); app.startPhoneDiscovery(relays); relays.start(); });
            attached = true;
            if (ownedBrowser && !relayPage.isEmpty()) {
                // Exercises the same user-visible "add computer address" operation as the panel.
                // The caller opts into retaining this verified, credential-free LAN bookmark.
                String issue = null;
                for (int attempt = 0; attempt < 10; attempt++) {
                    CompletableFuture<String> verified = new CompletableFuture<>();
                    runOnMainSync(() -> app.saveBrowserRelay(relayPage, verified::complete));
                    issue = verified.get(15, TimeUnit.SECONDS);
                    if (issue == null || !issue.contains("请先连接")) break;
                    SystemClock.sleep(400);
                }
                if (issue != null) throw new IllegalStateException(issue);
                report.putString("savedRelay", "verified");
            }
            long start = SystemClock.elapsedRealtime();
            boolean[] selected = {false};
            while (!selected[0] && SystemClock.elapsedRealtime() - start < 30_000) {
                runOnMainSync(() -> {
                    for (NearbyPhones.Phone phone : app.nearbyPhones()) {
                        if (fixtureName.equals(phone.name) && (!ownedBrowser || browserPort == phone.port)
                                && (relayPage.isEmpty() || !phone.route.isEmpty())) {
                            app.connectPhone(phone);
                            selected[0] = true;
                            break;
                        }
                    }
                });
                if (!selected[0]) SystemClock.sleep(200);
            }
            if (!selected[0]) throw new IllegalStateException("Fixture not found on the active LAN.");
            report.putString("discovery", "matched fixture");
            sendStatus(1, new Bundle(report));
            long invited = SystemClock.elapsedRealtime();
            long inspected = Long.MIN_VALUE;
            AtomicReference<PortalPhoto> ready = new AtomicReference<>();
            while (SystemClock.elapsedRealtime() - invited < 100_000) {
                runOnMainSync(() -> {
                    PortalPhoto photo = app.photo;
                    ready.set(photo != null && photo.remoteId != null && photo.geometry != null ? photo : null);
                });
                PortalPhoto photo = ready.get();
                if (photo == null || photo.generation == inspected) {
                    SystemClock.sleep(250);
                    continue;
                }
                inspected = photo.generation;
                if (!expectedHash.equals(hash(app, photo))) continue;
                JSONObject scene = photo.metadata(app);
                int count = scene.getInt("count");
                if (count <= 0) throw new IllegalStateException("The selected photo produced no Gaussians.");
                report.putString("sourceImage", "SHA-256 matched");
                report.putString("gaussians", String.valueOf(count));
                report.putString("afterInvitationMs", String.valueOf(SystemClock.elapsedRealtime() - invited));
                report.putString("inferenceLocation", scene.optJSONObject("provenance") == null ? "unreported"
                        : scene.getJSONObject("provenance").optString("inferenceLocation", "unreported"));
                result = Activity.RESULT_OK;
                break;
            }
            if (result != Activity.RESULT_OK) throw new IllegalStateException("The selected photo and reconstructed scene did not arrive.");
        } catch (Exception error) {
            // Keep filenames, endpoints, account data and invitation credentials out of reports.
            report.putString("error", error instanceof IllegalStateException ? error.getMessage() : error.getClass().getSimpleName());
        } finally {
            if (attached) runOnMainSync(() -> { relays.stop(); app.stopPhoneDiscovery(); app.detach(listener); });
        }
        finish(result, report);
    }

    private String hash(PortalApp app, PortalPhoto photo) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream src = photo.open(app, photo.image)) {
            byte[] chunk = new byte[32768];
            for (int n; (n = src.read(chunk)) != -1;) digest.update(chunk, 0, n);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
        return hex.toString();
    }
}
