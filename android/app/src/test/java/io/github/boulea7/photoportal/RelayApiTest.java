package io.github.boulea7.photoportal;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.Assert.*;

public class RelayApiTest {
    @Test public void acceptsLocalOriginsAndSuppliesTheDefaultPort() {
        assertEquals("http://192.168.8.1:8787", RelayApi.origin("192.168.8.1/"));
        assertEquals("https://desk.local:9443", RelayApi.origin("https://desk.local:9443"));
        assertEquals("http://[fd44::21]:8787", RelayApi.origin("http://[fd44::21]"));
        assertEquals("http://[::1]:8400", RelayApi.origin("http://[::1]:8400/"));
        assertEquals("http://10.0.2.2:8787", RelayApi.origin("10.0.2.2"));
    }

    @Test public void refusesCredentialsAndNonlocalAddressesBeforeConnecting() {
        for (String value : new String[]{"https://example.com", "http://8.8.8.8", "http://[2001:db8::1]",
                "http://name:password@desk.local", "http://192.168.1.5/phone/#s=borrowed", "file:///tmp/a",
                "http://desk.local:65536", "http://0177.0.0.1"}) {
            assertThrows(IllegalArgumentException.class, () -> RelayApi.origin(value));
        }
    }

    @Test public void pairsPhoneOnlyToTheHeadsetsChosenOrigin() throws Exception {
        JSONObject data = new JSONObject().put("id", "example_room").put("viewerToken", "exampleViewer")
                .put("phoneToken", "examplePhone").put("pairCode", "ABCD-EFGH")
                .put("phoneUrl", "https://unused.invalid/phone/");
        RelayApi.Session pair = new RelayApi.Session("192.168.1.7:8787", data);
        assertEquals("http://192.168.1.7:8787/phone/#s=example_room&t=examplePhone", pair.phoneUrl());
        assertEquals(pair.phoneUrl(), new RelayApi.Session(pair.origin, pair.serialize()).phoneUrl());
        assertThrows(IllegalArgumentException.class, () -> RelayApi.id("../outside"));
    }

    @Test public void rejectsAnOversizedStreamBeforeAppendingTheSurplus() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(3, RelayApi.copy(new ByteArrayInputStream(new byte[3]), out, 3));
        assertThrows(IOException.class, () -> RelayApi.copy(new ByteArrayInputStream(new byte[4]), new ByteArrayOutputStream(), 3));
    }
}
