package io.github.boulea7.photoportal;

import org.junit.Test;

import static org.junit.Assert.*;

public class RelayDiscoveryTest {
    @Test public void withdrawnServiceDisappearsAndLateResultCannotReplaceItsNewAdvertisement() {
        RelayDiscovery.Directory nearby = new RelayDiscovery.Directory();
        RelayDiscovery.Directory.Entry old = nearby.found("Portal@wifi", null);
        assertTrue(nearby.resolved(old, "old-origin"));
        nearby.lost("Portal@wifi");
        assertTrue(nearby.addresses().isEmpty());
        RelayDiscovery.Directory.Entry current = nearby.found("Portal@wifi", null);
        assertTrue(nearby.resolved(current, "new-origin"));
        assertFalse(nearby.resolved(old, "old-origin"));
        assertEquals(java.util.Collections.singleton("new-origin"), nearby.addresses());
    }

    @Test public void oneServiceMayLeaveWhileAnotherStillAdvertisesTheSameAddress() {
        RelayDiscovery.Directory nearby = new RelayDiscovery.Directory();
        RelayDiscovery.Directory.Entry first = nearby.found("A@wifi", null);
        RelayDiscovery.Directory.Entry second = nearby.found("B@wifi", null);
        nearby.resolved(first, "one-origin");
        nearby.resolved(second, "one-origin");
        nearby.lost("A@wifi");
        assertTrue(nearby.addresses().contains("one-origin"));
        nearby.clear();
        assertFalse(nearby.resolved(second, "one-origin"));
        assertTrue(nearby.addresses().isEmpty());
    }
}
