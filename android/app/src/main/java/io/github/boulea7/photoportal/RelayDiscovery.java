package io.github.boulea7.photoportal;

import android.content.Context;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class RelayDiscovery {
    /** Distinguishes a newly advertised service from a late resolution with the same name. */
    static final class Directory {
        static final class Entry {
            final String key;
            final NsdServiceInfo service;
            String origin;
            Entry(String key, NsdServiceInfo service) { this.key = key; this.service = service; }
        }

        private final Map<String, Entry> services = new LinkedHashMap<>();
        Entry found(String key, NsdServiceInfo service) {
            if (services.containsKey(key)) return null;
            Entry entry = new Entry(key, service);
            services.put(key, entry);
            return entry;
        }
        boolean current(Entry entry) { return services.get(entry.key) == entry; }
        boolean resolved(Entry entry, String origin) {
            if (!current(entry)) return false;
            entry.origin = origin;
            return true;
        }
        void lost(String key) { services.remove(key); }
        void clear() { services.clear(); }
        Set<String> addresses() {
            Set<String> result = new LinkedHashSet<>();
            for (Entry entry : services.values()) if (entry.origin != null) result.add(entry.origin);
            return result;
        }
    }

    private final NsdManager nsd;
    private final Runnable changed;
    private final Directory directory = new Directory();
    private final ArrayDeque<Directory.Entry> pending = new ArrayDeque<>();
    private Discovery active;
    private boolean resolving;

    RelayDiscovery(Context context, Runnable changed) {
        nsd = context.getSystemService(NsdManager.class);
        this.changed = changed;
    }

    synchronized Set<String> addresses() { return directory.addresses(); }

    private static String key(NsdServiceInfo entry) {
        Network net = Build.VERSION.SDK_INT >= 33 ? entry.getNetwork() : null;
        return entry.getServiceName() + "@" + (net == null ? "" : net.getNetworkHandle());
    }

    private final class Discovery implements NsdManager.DiscoveryListener {
        public void onStartDiscoveryFailed(String type, int code) {
            synchronized (RelayDiscovery.this) { if (active == this) stop(); }
        }
        public void onStopDiscoveryFailed(String type, int code) {}
        public void onDiscoveryStopped(String type) {}
        public void onDiscoveryStarted(String type) {}
        public void onServiceLost(NsdServiceInfo service) {
            synchronized (RelayDiscovery.this) {
                if (active != this) return;
                directory.lost(key(service));
                changed.run();
            }
        }
        public void onServiceFound(NsdServiceInfo service) {
            synchronized (RelayDiscovery.this) {
                if (active != this) return;
                Directory.Entry entry = directory.found(key(service), service);
                if (entry != null) { pending.add(entry); resolveNext(); }
            }
        }
    }

    synchronized void start() {
        if (active != null || nsd == null) return;
        active = new Discovery();
        try { nsd.discoverServices("_photoportal._tcp.", NsdManager.PROTOCOL_DNS_SD, active); }
        catch (RuntimeException denied) { active = null; }
    }

    synchronized void stop() {
        Discovery previous = active;
        if (previous == null) return;
        active = null;
        pending.clear();
        directory.clear();
        changed.run();
        try { nsd.stopServiceDiscovery(previous); } catch (RuntimeException ignored) {}
    }

    private synchronized void resolveNext() {
        if (active == null || resolving) return;
        while (!pending.isEmpty() && !directory.current(pending.peek())) pending.remove();
        if (pending.isEmpty()) return;
        resolving = true;
        Directory.Entry target = pending.remove();
        try {
            nsd.resolveService(target.service, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo entry, int code) { finished(); }
                public void onServiceResolved(NsdServiceInfo entry) {
                    InetAddress host = entry.getHost();
                    if (host != null && entry.getPort() > 0) {
                        String literal = host.getHostAddress();
                        if (literal.contains(":")) literal = "[" + literal.replace("%", "%25") + "]";
                        synchronized (RelayDiscovery.this) {
                            if (directory.resolved(target, "http://" + literal + ":" + entry.getPort())) changed.run();
                        }
                    }
                    finished();
                }
            });
        } catch (RuntimeException denied) { finished(); }
    }

    private synchronized void finished() { resolving = false; resolveNext(); }
}
