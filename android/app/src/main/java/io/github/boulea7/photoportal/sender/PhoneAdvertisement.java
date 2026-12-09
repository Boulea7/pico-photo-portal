package io.github.boulea7.photoportal.sender;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.ext.SdkExtensions;
import android.provider.Settings;

import io.github.boulea7.photoportal.direct.DirectHost;
import io.github.boulea7.photoportal.direct.PhoneInvitationServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Advertises the phone while its sharing page is visible. No photo or grant is published in DNS. */
public final class PhoneAdvertisement implements AutoCloseable {
    public interface Listener extends PhoneInvitationServer.Listener {
        void registered(String visibleName);
        void registrationFailed();
    }

    private final NsdManager nsd;
    private final Context app;
    private final DirectHost.LanLink link;
    private final PhoneInvitationServer server;
    private final Listener events;
    private Registration active;
    private boolean closed;

    public PhoneAdvertisement(Context context, DirectHost.LanLink link, Listener events) throws IOException {
        app = context.getApplicationContext();
        this.link = link;
        this.events = events;
        nsd = app.getSystemService(NsdManager.class);
        if (nsd == null) throw new IOException("附近发现不可用");
        server = new PhoneInvitationServer(link.address, link::canReach, events);
        setDiscoverable(true);
    }

    private final class Registration implements NsdManager.RegistrationListener {
        private WifiManager.MulticastLock multicast;
        private boolean registered, withdrawing;
        private int withdrawals;

        void start() {
            if (Build.VERSION.SDK_INT < 33 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) < 7) {
                WifiManager wifi = app.getSystemService(WifiManager.class);
                if (wifi != null) {
                    multicast = wifi.createMulticastLock("PhotoPortal:phone-discovery");
                    multicast.acquire();
                }
            }
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceType("_pp-phone._tcp");
            info.setServiceName(deviceName(app));
            info.setPort(server.port());
            if (Build.VERSION.SDK_INT >= 33) info.setNetwork(link.network);
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, this);
        }

        void stop() {
            if (multicast != null && multicast.isHeld()) multicast.release();
            if (!registered || withdrawing || withdrawals >= 2) return;
            withdrawals++;
            withdrawing = true;
            try { nsd.unregisterService(this); }
            catch (IllegalArgumentException alreadyGone) { registered = false; }
        }

        @Override public void onServiceRegistered(NsdServiceInfo info) {
            synchronized (PhoneAdvertisement.this) {
                registered = true;
                if (active == this) events.registered(info.getServiceName());
                else stop();
            }
        }

        @Override public void onRegistrationFailed(NsdServiceInfo info, int code) {
            synchronized (PhoneAdvertisement.this) {
                stop();
                if (active == this) { active = null; events.registrationFailed(); }
            }
        }

        @Override public void onServiceUnregistered(NsdServiceInfo info) {
            synchronized (PhoneAdvertisement.this) { registered = false; }
        }

        @Override public void onUnregistrationFailed(NsdServiceInfo info, int code) {
            synchronized (PhoneAdvertisement.this) {
                withdrawing = false;
                if (active != this) stop();
            }
        }
    }

    private static String deviceName(Context context) {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (name == null || name.trim().isEmpty()) name = Build.MODEL;
        if (name == null) return "Android 手机";
        StringBuilder text = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < name.length();) {
            int c = name.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) continue;
            String next = new String(Character.toChars(c));
            bytes += next.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 55) break;
            text.append(next);
        }
        String clean = text.toString().trim();
        return clean.isEmpty() ? "Android 手机" : clean;
    }

    public synchronized void setDiscoverable(boolean visible) {
        // A fresh listener for each registration keeps late NSD callbacks from withdrawing a newer advertisement.
        if (!visible) {
            Registration previous = active;
            active = null;
            if (previous != null) previous.stop();
        } else if (active == null && !closed) {
            Registration registration = new Registration();
            active = registration;
            try { registration.start(); }
            catch (RuntimeException unavailable) {
                active = null;
                registration.stop();
                events.registrationFailed();
            }
        }
    }

    public void publish(String revision, SelectedPhoto photo) { server.publish(revision, photo.mime, photo.bytes); }
    public void clearPhoto() { server.clearPhoto(); }
    public void suspendPhoto(boolean value) { server.suspendPhoto(value); }

    @Override public synchronized void close() {
        closed = true;
        server.close();
        setDiscoverable(false);
    }
}
