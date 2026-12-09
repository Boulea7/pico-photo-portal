package io.github.boulea7.photoportal;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

final class RelayDiscovery {
    private final NsdManager nsd;
    private final Consumer<String> result;
    private final ArrayDeque<NsdServiceInfo> pending = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();
    private boolean running, resolving;

    RelayDiscovery(Context context, Consumer<String> result) {
        nsd = context.getSystemService(NsdManager.class);
        this.result = result;
    }

    private final NsdManager.DiscoveryListener callback = new NsdManager.DiscoveryListener() {
        public void onStartDiscoveryFailed(String type, int code) { stop(); }
        public void onStopDiscoveryFailed(String type, int code) {}
        public void onDiscoveryStopped(String type) {}
        public void onDiscoveryStarted(String type) {}
        public void onServiceLost(NsdServiceInfo service) { synchronized (RelayDiscovery.this) { seen.remove(service.getServiceName()); } }
        public void onServiceFound(NsdServiceInfo service) {
            synchronized (RelayDiscovery.this) {
                if (running && seen.add(service.getServiceName())) { pending.add(service); resolveNext(); }
            }
        }
    };

    synchronized void start() {
        if (running || nsd == null) return;
        running = true;
        try { nsd.discoverServices("_photoportal._tcp.", NsdManager.PROTOCOL_DNS_SD, callback); }
        catch (RuntimeException denied) { running = false; }
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        pending.clear();
        seen.clear();
        try { nsd.stopServiceDiscovery(callback); } catch (RuntimeException ignored) {}
    }

    private synchronized void resolveNext() {
        if (!running || resolving || pending.isEmpty()) return;
        resolving = true;
        NsdServiceInfo service = pending.remove();
        try {
            nsd.resolveService(service, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo entry, int code) { resolved(); }
                public void onServiceResolved(NsdServiceInfo entry) {
                    InetAddress host = entry.getHost();
                    if (host != null && entry.getPort() > 0) {
                        String literal = host.getHostAddress();
                        if (literal.contains(":")) literal = "[" + literal.replace("%", "%25") + "]";
                        synchronized (RelayDiscovery.this) {
                            if (running) result.accept("http://" + literal + ":" + entry.getPort());
                        }
                    }
                    resolved();
                }
            });
        } catch (RuntimeException denied) { resolved(); }
    }

    private synchronized void resolved() { resolving = false; resolveNext(); }
}
