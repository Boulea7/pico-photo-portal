package io.github.boulea7.photoportal.direct;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;

import io.github.boulea7.photoportal.depth.DeviceDepth;

import org.json.JSONObject;

import java.io.IOException;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.LinkedHashSet;
import java.util.Set;

/** The user-owned listener lives across the library and immersive activities. */
public final class DirectHost {
    private final DirectServer server;
    private final Advertisement advertisement;
    private final LanLink link;

    private DirectHost(DirectServer server, Context app, LanLink link) {
        this.server = server;
        this.link = link;
        NsdManager manager;
        try { manager = app.getSystemService(NsdManager.class); }
        catch (RuntimeException unsupported) { manager = null; }
        advertisement = new Advertisement(manager);
        advertisement.start(server.port(), link.network);
    }

    public static DirectHost start(Context context) throws IOException {
        Context app = context.getApplicationContext();
        LanLink link = lanAddress(app);
        AssetManager assets = app.getAssets();
        DirectAssets files = new DirectAssets(assets::open);
        DirectAssets.Generator generator = (bytes, cancelled) -> {
            DeviceDepth.Scene scene = DeviceDepth.reconstruct(app, bytes, cancelled);
            return new DirectAssets.Scene(scene.json, scene.splat, null);
        };
        DirectServer server;
        try {
            server = new DirectServer(link.address, 8787, files, generator);
        } catch (BindException busy) {
            // The QR and manual address always include the port actually assigned.
            server = new DirectServer(link.address, 0, files, generator);
        }
        return new DirectHost(server, app, link);
    }

    public String origin() {
        return server.origin();
    }

    public LanLink link() { return link; }

    public JSONObject invitePhone() throws IOException { return server.invitePhone(); }

    public void retireRoom(String id) { server.retireRoom(id); }

    public JSONObject prepareImport(String mime, byte[] image) throws IOException { return server.prepareImport(mime, image); }

    public boolean finishInvitation(String id, boolean accepted) { return server.finishInvitation(id, accepted); }

    public JSONObject stagePhonePhoto(String id, String mime, byte[] image) throws IOException {
        return server.stagePhonePhoto(id, mime, image);
    }

    public void stop() {
        server.close();
        advertisement.stop();
    }

    private static final class Advertisement implements NsdManager.RegistrationListener {
        private final NsdManager manager;
        private boolean requested, stopped, withdrawing;
        private int withdrawals;

        Advertisement(NsdManager manager) { this.manager = manager; }

        synchronized void start(int port, Network network) {
            if (manager == null) return;
            try {
                NsdServiceInfo info = new NsdServiceInfo();
                info.setServiceName("PICO Photo Portal");
                info.setServiceType("_photoportal._tcp");
                info.setPort(port);
                info.setAttribute("version", "1");
                if (Build.VERSION.SDK_INT >= 33) info.setNetwork(network);
                // Android negotiates a unique instance name if another headset is already advertising.
                requested = true;
                manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, this);
            } catch (RuntimeException unavailable) {
                // Discovery is optional on networks that block multicast; the address and code still work.
                requested = false;
            }
        }

        synchronized void stop() {
            stopped = true;
            withdraw();
        }

        private void withdraw() {
            if (!requested || withdrawing || withdrawals >= 2) return;
            withdrawals++;
            withdrawing = true;
            try { manager.unregisterService(this); }
            catch (RuntimeException pendingOrGone) { withdrawing = false; }
        }

        @Override public synchronized void onServiceRegistered(NsdServiceInfo info) {
            // A quick disconnect can race registration on the system NSD callback thread.
            if (stopped) withdraw();
        }

        @Override public synchronized void onRegistrationFailed(NsdServiceInfo info, int error) {
            requested = false;
        }

        @Override public synchronized void onServiceUnregistered(NsdServiceInfo info) {
            requested = false;
        }

        @Override public synchronized void onUnregistrationFailed(NsdServiceInfo info, int error) {
            withdrawing = false;
            if (stopped) withdraw();
        }
    }

    public static final class LanLink {
        public final Network network;
        public final InetAddress address;
        public final int prefixLength;

        public LanLink(Network network, InetAddress address, int prefixLength) {
            this.network = network;
            this.address = address;
            this.prefixLength = prefixLength;
        }

        public boolean canReach(InetAddress peer) {
            if (peer == null || peer.equals(address) || !DirectServer.lanPeer(peer) || peer.isLoopbackAddress()
                    || peer.isMulticastAddress() || peer.isAnyLocalAddress()) return false;
            byte[] local = address.getAddress(), remote = peer.getAddress();
            if (local.length != remote.length || prefixLength <= 0 || prefixLength > local.length * 8) return false;
            for (int bit = 0; bit < prefixLength; bit += 8) {
                int mask = 0xff << Math.max(0, bit + 8 - prefixLength);
                if (((local[bit / 8] ^ remote[bit / 8]) & mask) != 0) return false;
            }
            if (remote.length == 4 && prefixLength < 31) {
                long addressBits = 0;
                for (byte octet : remote) addressBits = (addressBits << 8) | (octet & 0xff);
                long hostMask = (1L << (32 - prefixLength)) - 1;
                long hostBits = addressBits & hostMask;
                if (hostBits == 0 || hostBits == hostMask) return false;
            }
            return true;
        }
    }

    public static LanLink lanAddress(Context app) throws IOException {
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        if (manager == null) throw new IOException("无法读取当前网络");
        Set<Network> networks = new LinkedHashSet<>();
        Network active = manager.getActiveNetwork();
        if (active != null) networks.add(active);
        for (Network network : manager.getAllNetworks()) networks.add(network);
        LanLink ipv6 = null;
        for (Network network : networks) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
            LinkProperties links = manager.getLinkProperties(network);
            if (links == null) continue;
            for (LinkAddress link : links.getLinkAddresses()) {
                InetAddress ip = link.getAddress();
                if (!DirectServer.lanPeer(ip) || ip.isLoopbackAddress()) continue;
                if (ip instanceof Inet4Address) return new LanLink(network, ip, link.getPrefixLength());
                // A link-local IPv6 zone belongs to the headset; a phone cannot reuse it in a QR.
                if (ipv6 == null && !ip.isLinkLocalAddress()) {
                    ipv6 = new LanLink(network, InetAddress.getByAddress(ip.getAddress()), link.getPrefixLength());
                }
            }
        }
        if (ipv6 != null) return ipv6;
        throw new IOException("请让头显和手机连接同一个 Wi-Fi，或让头显连接手机热点");
    }
}
