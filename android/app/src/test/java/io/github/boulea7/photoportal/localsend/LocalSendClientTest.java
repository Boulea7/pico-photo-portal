package io.github.boulea7.photoportal.localsend;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

public class LocalSendClientTest {
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jVn0AAAAASUVORK5CYII=");
    private static final String PREFIX = "/api/localsend/v2/";
    private ServerSocket server;
    private Thread listener;
    private volatile Throwable error;
    private LocalSendClient client;
    private final List<String> downloads = new CopyOnWriteArrayList<>();
    private volatile JSONObject files;
    private volatile boolean sharing = true;
    private volatile int prepStatus = 200;
    private volatile String responsePeer = "test-sender";
    private volatile String query, mime = "application/octet-stream";
    private volatile byte[] data = PNG;
    private volatile int preparations, outside;

    @Before public void start() throws Exception {
        files = new JSONObject().put("photo-a", entry("photo-a", "A.png", "image/png", PNG.length))
                .put("photo/b?c", entry("photo/b?c", "B.png", "application/octet-stream", PNG.length))
                .put("doc", entry("doc", "Private.pdf", "application/pdf", 10))
                .put("big", entry("big", "Big.png", "image/png", LocalSendClient.MAX_IMAGE + 1L))
                .put("bad", entry("mismatch", "Bad.png", "image/png", PNG.length));
        server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        listener = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) { socket.setSoTimeout(3000); serve(socket); }
                catch (Throwable failure) { if (!server.isClosed()) error = failure; return; }
            }
        }, "localsend-test");
        listener.setDaemon(true);
        listener.start();
        URL base = new URL("http://127.0.0.1:" + server.getLocalPort());
        client = new LocalSendClient(path -> (HttpURLConnection) new URL(base, path).openConnection(Proxy.NO_PROXY));
    }

    @After public void stop() throws Exception {
        client.close(); server.close(); listener.join(2000);
        if (error != null) throw new AssertionError(error);
    }

    private static JSONObject entry(String id, String name, String type, long size) throws Exception {
        return new JSONObject().put("id", id).put("fileName", name).put("fileType", type).put("size", size);
    }

    private JSONObject peer(String fingerprint) throws Exception {
        return new JSONObject().put("alias", "Test Phone").put("fingerprint", fingerprint).put("version", "2.2").put("download", sharing);
    }

    private static void send(Socket socket, int code, byte[] body, String... headers) throws IOException {
        StringBuilder reply = new StringBuilder("HTTP/1.1 ").append(code).append(" Fixture\r\n");
        for (String header : headers) reply.append(header).append("\r\n");
        reply.append("Content-Length: ").append(body.length).append("\r\nConnection: close\r\n\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(reply.toString().getBytes(StandardCharsets.US_ASCII));
        try { out.write(body); }
        catch (SocketException closedAfterHeaders) {
            if (body.length < 512 * 1024) throw closedAfterHeaders;
        }
    }

    private void serve(Socket socket) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String[] request = in.readLine().split(" ");
        String line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            assertFalse("Portal credentials must stay out of LocalSend", line.regionMatches(true, 0, "Authorization:", 0, 14));
        }
        URI target = URI.create(request[1]);
        if (target.getPath().equals("/other")) { outside++; send(socket, 200, PNG); return; }
        switch (target.getPath().substring(PREFIX.length())) {
            case "info" -> send(socket, 200, peer("test-sender").toString().getBytes(StandardCharsets.UTF_8));
            case "prepare-download" -> {
                preparations++;
                assertEquals("POST", request[0]);
                query = target.getRawQuery();
                byte[] bytes = new JSONObject().put("info", peer(responsePeer)).put("sessionId", "sample test")
                        .put("files", files).toString().getBytes(StandardCharsets.UTF_8);
                if (prepStatus == 302) send(socket, prepStatus, bytes, "Location: /other");
                else send(socket, prepStatus, bytes);
            }
            case "download" -> {
                assertEquals("GET", request[0]);
                downloads.add(URLDecoder.decode(target.getRawQuery(), "UTF-8"));
                send(socket, 200, data, "Content-Type: " + mime);
            }
            default -> send(socket, 404, new byte[]{1});
        }
    }

    @Test public void browseChecksActualModeBeforeRequestingConsent() throws Exception {
        sharing = false;
        var peer = client.inspect();
        assertFalse(peer.sharing);
        assertThrows(LocalSendClient.Problem.class, () -> client.prepare(peer, null, null));
        assertEquals(0, preparations);
        assertTrue(downloads.isEmpty());
    }

    @Test public void consentGivesOnlyPhotoMetadataAndOneExplicitSelectionDownloads() throws Exception {
        var peer = client.inspect();
        var session = client.prepare(peer, null, null);
        assertEquals(2, session.photos.size());
        assertTrue(downloads.isEmpty());
        assertEquals("B.png", session.photos.get(1).name);
        assertArrayEquals(PNG, client.download(session, session.photos.get(1)));
        assertEquals(List.of("sessionId=sample test&fileId=photo/b?c"), downloads);
        var refreshed = client.prepare(peer, null, session);
        assertEquals("sessionId=sample+test", query);
        assertThrows(LocalSendClient.Problem.class, () -> client.download(refreshed, session.photos.get(1)));
        assertArrayEquals(PNG, client.download(refreshed, refreshed.photos.get(0)));
        assertEquals("sessionId=sample test&fileId=photo-a", downloads.get(1));
    }

    @Test public void rejectedAndPinRequiredNeverDownloadAnyFile() throws Exception {
        var peer = client.inspect();
        prepStatus = 403;
        assertEquals(403, assertThrows(LocalSendClient.Status.class, () -> client.prepare(peer, null, null)).code);
        prepStatus = 401;
        assertEquals(401, assertThrows(LocalSendClient.Status.class, () -> client.prepare(peer, null, null)).code);
        prepStatus = 200;
        assertEquals(2, client.prepare(peer, "12 34", null).photos.size());
        assertEquals("pin=12+34", query);
        assertTrue(downloads.isEmpty());
    }

    @Test public void redirectAndSourceChangeDoNotStartAFileTransfer() throws Exception {
        var peer = client.inspect();
        prepStatus = 302;
        assertEquals(302, assertThrows(LocalSendClient.Status.class, () -> client.prepare(peer, null, null)).code);
        assertEquals(0, outside);
        prepStatus = 200;
        responsePeer = "different-sender";
        assertThrows(LocalSendClient.Problem.class, () -> client.prepare(peer, null, null));
        assertTrue(downloads.isEmpty());
    }

    @Test public void rejectsDifferentSizeContentSignatureOrDigest() throws Exception {
        var peer = client.inspect();
        var session = client.prepare(peer, null, null);
        data = new byte[]{1};
        assertThrows(LocalSendClient.Problem.class, () -> client.download(session, session.photos.get(0)));
        data = new byte[PNG.length];
        assertThrows(LocalSendClient.Problem.class, () -> client.download(session, session.photos.get(0)));
        data = PNG;
        files.getJSONObject("photo-a").put("sha256", "0".repeat(64));
        var withDigest = client.prepare(peer, null, session);
        assertThrows(LocalSendClient.Problem.class, () -> client.download(withDigest, withDigest.photos.get(0)));
    }

    @Test public void metadataLimitAppliesBeforeDisplayingOrDownloading() throws Exception {
        files.getJSONObject("photo-a").put("preview", "x".repeat(520 * 1024));
        var peer = client.inspect();
        assertThrows(LocalSendClient.Problem.class, () -> client.prepare(peer, null, null));
        assertTrue(downloads.isEmpty());
    }

    @Test public void localAddressesKeepTheSharedSchemeAndPort() throws Exception {
        assertEquals("http://192.168.1.9:53317", LocalSendLan.address("192.168.1.9").toString());
        assertEquals("http://phone.local:53319", LocalSendLan.address("http://Phone.local:53319/").toString());
        assertEquals("https://phone.local:443", LocalSendLan.address("https://phone.local").toString());
        assertEquals("http://[fd00::1]:53317", LocalSendLan.address("[fd00::1]:53317").toString());
        for (String invalid : List.of("example.com", "127.0.0.1", "localhost", "224.0.0.167", "8.8.8.8",
                "10.1.0.1:70000", "http://user@phone.local", "http://phone.local/path", "http://phone.local?pin=sample",
                "https://phone.local#fragment", "http://[::1]", "010.1.1.2")) {
            assertThrows(invalid, IOException.class, () -> LocalSendLan.address(invalid));
        }
    }
}
