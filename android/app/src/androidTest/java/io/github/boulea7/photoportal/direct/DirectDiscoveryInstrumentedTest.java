package io.github.boulea7.photoportal.direct;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Run on a Wi-Fi/Ethernet Android emulator or headset with the platform DNS-SD service. */
@SuppressWarnings("deprecation")
public final class DirectDiscoveryInstrumentedTest extends InstrumentationTestCase {
    public void testDiscoversBothListenerPortsAndWithdrawsStoppedHost() throws Exception {
        Context app = getInstrumentation().getTargetContext();
        NsdManager nsd = app.getSystemService(NsdManager.class);
        assertNotNull("Android NSD service is required for nearby discovery", nsd);
        Browser browser = new Browser();
        DirectHost first = null, second = null;
        boolean browsing = false;
        try {
            nsd.discoverServices("_photoportal._tcp", NsdManager.PROTOCOL_DNS_SD, browser);
            browsing = true;
            assertTrue("Discovery did not start", browser.started.await(8, TimeUnit.SECONDS));
            first = DirectHost.start(app);
            second = DirectHost.start(app);
            int firstPort = URI.create(first.origin()).getPort();
            int secondPort = URI.create(second.origin()).getPort();
            assertTrue("The second listener must advertise its assigned port", firstPort != secondPort);
            Map<Integer, String> names = new HashMap<>();
            long deadline = SystemClock.elapsedRealtime() + 20_000;
            while (SystemClock.elapsedRealtime() < deadline && names.size() < 2) {
                NsdServiceInfo found = browser.found.poll(600, TimeUnit.MILLISECONDS);
                if (found == null || !found.getServiceName().startsWith("PICO Photo Portal")) continue;
                NsdServiceInfo resolved = resolve(nsd, found);
                if (resolved != null && (resolved.getPort() == firstPort || resolved.getPort() == secondPort)) {
                    names.put(resolved.getPort(), resolved.getServiceName());
                }
            }
            assertEquals("DNS-SD must resolve both actual ports", 2, names.size());
            assertFalse("Android must resolve instance-name conflicts", names.get(firstPort).equals(names.get(secondPort)));
            assertHealthy(second.origin());
            second.stop();
            String removed = names.get(secondPort);
            boolean withdrawn = false;
            deadline = SystemClock.elapsedRealtime() + 12_000;
            while (SystemClock.elapsedRealtime() < deadline && !withdrawn) {
                withdrawn = removed.equals(browser.lost.poll(500, TimeUnit.MILLISECONDS));
            }
            assertTrue("Stopping the host must withdraw its DNS-SD service", withdrawn);
            assertHealthy(first.origin());
        } finally {
            if (second != null) second.stop();
            if (first != null) first.stop();
            if (browsing) {
                try { nsd.stopServiceDiscovery(browser); } catch (IllegalArgumentException alreadyGone) {}
            }
        }
    }

    private static void assertHealthy(String origin) throws Exception {
        HttpURLConnection health = (HttpURLConnection) URI.create(origin + "/api/health").toURL().openConnection(Proxy.NO_PROXY);
        try {
            health.setConnectTimeout(3000);
            health.setReadTimeout(3000);
            assertEquals(200, health.getResponseCode());
        } finally { health.disconnect(); }
    }

    private static NsdServiceInfo resolve(NsdManager nsd, NsdServiceInfo service) throws InterruptedException {
        BlockingQueue<NsdServiceInfo> result = new LinkedBlockingQueue<>();
        CountDownLatch finished = new CountDownLatch(1);
        nsd.resolveService(service, new NsdManager.ResolveListener() {
            @Override public void onServiceResolved(NsdServiceInfo info) {
                result.offer(info);
                finished.countDown();
            }
            @Override public void onResolveFailed(NsdServiceInfo info, int error) { finished.countDown(); }
        });
        finished.await(3, TimeUnit.SECONDS);
        return result.poll();
    }

    private static final class Browser implements NsdManager.DiscoveryListener {
        final BlockingQueue<NsdServiceInfo> found = new LinkedBlockingQueue<>();
        final BlockingQueue<String> lost = new LinkedBlockingQueue<>();
        final CountDownLatch started = new CountDownLatch(1);
        @Override public void onDiscoveryStarted(String type) { started.countDown(); }
        @Override public void onServiceFound(NsdServiceInfo info) { found.offer(info); }
        @Override public void onServiceLost(NsdServiceInfo info) { lost.offer(info.getServiceName()); }
        @Override public void onDiscoveryStopped(String type) {}
        @Override public void onStartDiscoveryFailed(String type, int error) {}
        @Override public void onStopDiscoveryFailed(String type, int error) {}
    }
}
