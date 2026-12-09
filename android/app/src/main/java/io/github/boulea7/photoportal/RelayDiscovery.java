package io.github.boulea7.photoportal;

import android.content.Context;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import io.github.boulea7.photoportal.direct.DirectHost;

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class RelayDiscovery {
    /** Distinguishes a newly advertised service from a late resolution with the same name. */
    static final class Directory {
        static final class Entry {
            final String key;
            final NsdServiceInfo service;
            String origin;
            NsdServiceInfo endpoint;
            String browserPage;
            BrowserPhoneDirectory.Host browserRelay;
            boolean probing;
            int retries;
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
        Map<String, NsdServiceInfo> endpoints() {
            Map<String, NsdServiceInfo> result = new LinkedHashMap<>();
            for (Entry entry : services.values()) if (entry.endpoint != null) result.put(entry.key, entry.endpoint);
            return result;
        }
        Set<String> browserPages() {
            List<String> pages = new ArrayList<>();
            for (Entry entry : services.values()) if (entry.browserPage != null) pages.add(entry.browserPage);
            pages.sort(Comparator.comparing((String page) -> !page.toLowerCase(Locale.ROOT).contains(".local:"))
                    .thenComparing(String.CASE_INSENSITIVE_ORDER));
            return new LinkedHashSet<>(pages);
        }
    }

    private final NsdManager nsd;
    private final Context app;
    private final Runnable changed;
    private final String serviceType;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Directory directory = new Directory();
    private final ArrayDeque<Directory.Entry> pending = new ArrayDeque<>();
    private Discovery active;
    private Network browsedNetwork;
    private Directory.Entry resolving;
    private Runnable resolutionDeadline;
    private final Runnable retryPages = this::refreshBrowserPages;
    private static final ThreadPoolExecutor PAGE_CHECKS = new ThreadPoolExecutor(2, 2, 20, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), work -> {
                Thread thread = new Thread(work, "portal-browser-entry");
                thread.setDaemon(true);
                return thread;
            });
    static { PAGE_CHECKS.allowCoreThreadTimeOut(true); }

    RelayDiscovery(Context context, Runnable changed) {
        this(context, "_photoportal._tcp.", changed);
    }

    RelayDiscovery(Context context, String serviceType, Runnable changed) {
        app = context.getApplicationContext();
        nsd = context.getSystemService(NsdManager.class);
        this.serviceType = serviceType;
        this.changed = changed;
    }

    synchronized Set<String> addresses() { return directory.addresses(); }
    synchronized Set<String> browserPages() { return directory.browserPages(); }
    synchronized List<BrowserPhoneDirectory.Host> browserRelays() {
        List<BrowserPhoneDirectory.Host> hosts = new ArrayList<>();
        for (Directory.Entry entry : directory.services.values()) if (entry.browserRelay != null) hosts.add(entry.browserRelay);
        return hosts;
    }
    synchronized Map<String, NsdServiceInfo> endpoints() { return directory.endpoints(); }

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
        start(null);
    }

    synchronized void start(Network network) {
        if (nsd == null) return;
        if (active != null) {
            if (network == null || java.util.Objects.equals(browsedNetwork, network)) return;
            stop();
        }
        browsedNetwork = network;
        active = new Discovery();
        try {
            if (network != null && Build.VERSION.SDK_INT >= 33) {
                nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, network, main::post, active);
            } else nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, active);
            if (serviceType.equals("_photoportal._tcp.")) main.postDelayed(retryPages, 20_000);
        }
        catch (RuntimeException denied) { active = null; }
    }

    synchronized void stop() {
        Discovery previous = active;
        if (previous == null) return;
        active = null;
        browsedNetwork = null;
        main.removeCallbacks(retryPages);
        if (resolutionDeadline != null) main.removeCallbacks(resolutionDeadline);
        resolving = null;
        resolutionDeadline = null;
        pending.clear();
        directory.clear();
        changed.run();
        try { nsd.stopServiceDiscovery(previous); } catch (RuntimeException ignored) {}
    }

    private synchronized void resolveNext() {
        if (active == null || resolving != null) return;
        while (!pending.isEmpty() && !directory.current(pending.peek())) pending.remove();
        if (pending.isEmpty()) return;
        Directory.Entry target = pending.remove();
        resolving = target;
        // A stale system callback from a departed network must not block the next LAN's resolver.
        resolutionDeadline = () -> finished(target);
        main.postDelayed(resolutionDeadline, 9000);
        try {
            nsd.resolveService(target.service, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo entry, int code) {
                    synchronized (RelayDiscovery.this) {
                        // Older NSD implementations can share one resolver slot with a second service browser.
                        if ((code == NsdManager.FAILURE_ALREADY_ACTIVE || code == NsdManager.FAILURE_MAX_LIMIT)
                                && resolving == target && directory.current(target) && target.retries++ < 4) {
                            main.postDelayed(() -> {
                                synchronized (RelayDiscovery.this) {
                                    if (directory.current(target)) { pending.add(target); resolveNext(); }
                                }
                            }, 500L * target.retries);
                        }
                    }
                    finished(target);
                }
                public void onServiceResolved(NsdServiceInfo entry) {
                    InetAddress host = entry.getHost();
                    if (host == null && Build.VERSION.SDK_INT >= 34 && !entry.getHostAddresses().isEmpty()) {
                        host = entry.getHostAddresses().get(0);
                    }
                    if (host != null && entry.getPort() > 0) {
                        String literal = host.getHostAddress();
                        if (literal.contains(":")) literal = "[" + literal.replace("%", "%25") + "]";
                        synchronized (RelayDiscovery.this) {
                            if (directory.resolved(target, "http://" + literal + ":" + entry.getPort())) {
                                target.endpoint = entry;
                                if (serviceType.equals("_photoportal._tcp.")) checkBrowserPage(target);
                                changed.run();
                            }
                        }
                    }
                    finished(target);
                }
            });
        } catch (RuntimeException denied) { finished(target); }
    }

    private synchronized void finished(Directory.Entry target) {
        if (resolving != target) return;
        main.removeCallbacks(resolutionDeadline);
        resolving = null;
        resolutionDeadline = null;
        resolveNext();
    }

    static InetAddress peerOnLink(NsdServiceInfo service, DirectHost.LanLink link) {
        if (service.getPort() <= 0 || service.getPort() > 65535) return null;
        if (Build.VERSION.SDK_INT >= 33 && service.getNetwork() != null && !link.network.equals(service.getNetwork())) return null;
        if (Build.VERSION.SDK_INT >= 34) {
            for (InetAddress address : service.getHostAddresses()) if (link.canReach(address)) return address;
        }
        // Some headset NSD services populate only the legacy SRV address even with a newer Android API level.
        InetAddress legacy = service.getHost();
        return link.canReach(legacy) ? legacy : null;
    }

    private synchronized void refreshBrowserPages() {
        if (active == null) return;
        for (Directory.Entry entry : new ArrayList<>(directory.services.values())) {
            if (entry.endpoint != null) checkBrowserPage(entry);
        }
        main.postDelayed(retryPages, 20_000);
    }

    private void checkBrowserPage(Directory.Entry entry) {
        if (entry.probing) return;
        entry.probing = true;
        NsdServiceInfo endpoint = entry.endpoint;
        try {
            PAGE_CHECKS.execute(() -> {
                BrowserPhoneDirectory.Host relay = null;
                try {
                    DirectHost.LanLink link = DirectHost.lanAddress(app);
                    InetAddress peer = peerOnLink(endpoint, link);
                    if (peer != null) {
                        byte[] hostname = endpoint.getAttributes().get("host");
                        String publicName = BrowserSenderPage.localName(hostname);
                        String page = BrowserSenderPage.verify(link.network, peer, endpoint.getPort(), null, publicName);
                        if (page != null) {
                            // The SRV endpoint and public host TXT originate from the same network-scoped advertisement.
                            if (publicName != null) page = "http://" + publicName + ":" + endpoint.getPort() + "/nearby/";
                            relay = new BrowserPhoneDirectory.Host(link.network, peer, endpoint.getPort(), page, hostname);
                        }
                    }
                } catch (Exception unavailable) { }
                BrowserPhoneDirectory.Host verified = relay;
                main.post(() -> {
                    synchronized (RelayDiscovery.this) {
                        if (!directory.current(entry)) return;
                        entry.probing = false;
                        entry.browserRelay = verified;
                        String page = verified == null ? null : verified.page;
                        if (java.util.Objects.equals(entry.browserPage, page)) return;
                        entry.browserPage = page;
                        changed.run();
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) { entry.probing = false; }
    }
}
