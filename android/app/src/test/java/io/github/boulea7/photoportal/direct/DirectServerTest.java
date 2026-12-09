package io.github.boulea7.photoportal.direct;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Exercises the same TCP listener, phone modules, original photos, and packaged scenes that ship in the APK. */
public class DirectServerTest {
    private static final byte[] ALBUM = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAQABgDASIAAhEBAxEB/8QAGAAAAgMAAAAAAAAAAAAAAAAAAAYDBQf/xAAnEAAABQEGBwEAAAAAAAAAAAAAAQIFBjEDBCEjoeIREhQlUmGipP/EABUBAQEAAAAAAAAAAAAAAAAAAAME/8QAJhEAAQIEAwkAAAAAAAAAAAAAAQIDAAQFEQYh0RIUIkFhgaGi8P/aAAwDAQACEQMRAD8AR22JUy9A3tsSpl6CNtl1Owfq2BtuExTZpJS2EiL3etgfcptA2lJsB1GsPh6cqOXD5TrGctsSpl6AF1dZ4pXBNkwcpeXVYn8YADzNcUy4UNtlduYKbds8/rRJT3akWASn2TrH/9k=");
    private static final InetAddress LOCAL;
    static {
        try { LOCAL = InetAddress.getByAddress(new byte[]{127, 0, 0, 1}); }
        catch (IOException impossible) { throw new AssertionError(impossible); }
    }

    private DirectServer server;
    private DirectAssets assets;
    private Path root;
    private final AtomicInteger generated = new AtomicInteger();

    @Before public void start() throws Exception {
        root = Paths.get("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("web/phone/index.html"))) root = root.getParent();
        assertNotNull("Run from the pico-photo-portal checkout", root);
        assets = new DirectAssets(name -> Files.newInputStream(root.resolve(name.startsWith("phone/") ? "web" : "assets").resolve(name)));
        restart((bytes, cancelled) -> {
            generated.incrementAndGet();
            return generatedFixture(bytes);
        }, 30 * 60_000L);
    }

    @After public void stop() {
        if (server != null) server.close();
    }

    private void restart(DirectAssets.Generator generator, long ttl) throws IOException {
        if (server != null) server.close();
        server = new DirectServer(LOCAL, 0, assets, generator, ttl);
    }

    private static DirectAssets.Scene generatedFixture(byte[] image) {
        // Android instrumentation covers the model. Here the generator verifies dispatch, byte identity, and publication.
        byte[] splat = new byte[64];
        byte[] json = DirectHttp.object("count", 2, "engine", "protocol-fixture", "sourceSha256", DirectPhoto.sha256(image),
                "splatSha256", DirectPhoto.sha256(splat)).toString().getBytes(StandardCharsets.UTF_8);
        return new DirectAssets.Scene(json, splat, null);
    }

    private static final class Response {
        final int status;
        final long length;
        final String type;
        final byte[] bytes;
        Response(int status, long length, String type, byte[] bytes) {
            this.status = status; this.length = length; this.type = type; this.bytes = bytes;
        }
        JSONObject json(int expected) throws Exception {
            assertEquals(expected, status);
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private Response request(String method, String path, String token, byte[] body, String type, boolean chunked) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(server.origin() + path).toURL().openConnection(Proxy.NO_PROXY);
        try {
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(2000);
            c.setReadTimeout(5000);
            c.setRequestMethod(method);
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null || method.equals("POST")) {
                c.setDoOutput(true);
                if (chunked) c.setChunkedStreamingMode(128);
                else c.setFixedLengthStreamingMode(body == null ? 0 : body.length);
                if (type != null) c.setRequestProperty("Content-Type", type);
                try (OutputStream output = c.getOutputStream()) { if (body != null) output.write(body); }
            }
            int status = c.getResponseCode();
            try (InputStream input = status >= 400 ? c.getErrorStream() : c.getInputStream()) {
                return new Response(status, c.getContentLengthLong(), c.getContentType(), input == null ? new byte[0] : read(input));
            }
        } finally { c.disconnect(); }
    }

    private static byte[] read(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] block = new byte[32 * 1024];
        int n;
        while ((n = input.read(block)) != -1) buffer.write(block, 0, n);
        return buffer.toByteArray();
    }

    private Response get(String path, String token) throws IOException { return request("GET", path, token, null, null, false); }
    private Response post(String path, String token, JSONObject json) throws IOException {
        byte[] bytes = json == null ? null : json.toString().getBytes(StandardCharsets.UTF_8);
        return request("POST", path, token, bytes, "application/json", false);
    }
    private JSONObject grant() throws Exception { return post("/api/sessions", null, null).json(201); }
    private JSONObject pair(JSONObject grant) throws Exception {
        return post("/api/pair", null, DirectHttp.object("code", grant.getString("pairCode").toLowerCase(java.util.Locale.ROOT))).json(200);
    }
    private static String base(JSONObject grant) throws Exception { return "/api/sessions/" + grant.getString("id"); }
    private JSONObject stage(String base, String phone, byte[] bytes, boolean chunked) throws Exception {
        return request("POST", base + "/photo", phone, bytes, "image/jpeg", chunked).json(200);
    }
    private JSONObject action(String base, String token, String type, String id, String operation) throws Exception {
        return post(base + "/actions", token,
                DirectHttp.object("type", type, "photoId", id, "operationId", operation, "x", 0.35, "progress", 0.7)).json(200);
    }
    private JSONObject awaitScene(String base, String viewer, String photoId) throws Exception {
        JSONObject payload = post(base + "/reconstruct", viewer, DirectHttp.object("photoId", photoId)).json(202);
        for (int i = 0; i < 8; i++) {
            JSONObject job = payload.getJSONObject("state").getJSONObject("reconstruction");
            if (job.getString("status").equals("ready")) return job;
            assertEquals("processing", job.getString("status"));
            payload = get(base + "/events?after=" + payload.getLong("seq") + "&wait=500", viewer).json(200);
        }
        throw new AssertionError("Reconstruction did not publish its scene");
    }

    @Test public void aNearbyInvitationNeverSharesThePreviousPhotoAndOnlyAnAcceptedRoomCanStagePulls() throws Exception {
        JSONObject first = grant();
        String firstId = stage(base(first), first.getString("phoneToken"), ALBUM, false)
                .getJSONObject("state").getJSONObject("photo").getString("id");
        JSONObject declined = server.invitePhone();
        assertTrue(get(base(declined) + "/events", declined.getString("phoneToken")).json(200).getJSONObject("state").isNull("photo"));
        assertEquals(403, get(base(first) + "/photo/" + firstId, declined.getString("phoneToken")).status);
        assertThrows(IOException.class, () -> server.stagePhonePhoto(declined.getString("id"), "image/jpeg", ALBUM));
        assertTrue(server.finishInvitation(declined.getString("id"), false));
        assertEquals(404, get(base(declined) + "/events", declined.getString("phoneToken")).status);
        assertArrayEquals(ALBUM, get(base(first) + "/photo/" + firstId, first.getString("viewerToken")).bytes);

        JSONObject approved = server.invitePhone();
        assertFalse(server.finishInvitation(declined.getString("id"), true));
        assertTrue(server.finishInvitation(approved.getString("id"), true));
        assertEquals(404, get(base(first) + "/events", first.getString("phoneToken")).status);
        String roomId = approved.getString("id"), viewer = approved.getString("viewerToken");
        JSONObject photo = server.stagePhonePhoto(roomId, "image/jpeg", ALBUM).getJSONObject("state").getJSONObject("photo");
        String photoId = photo.getString("id");
        assertEquals(DirectPhoto.sha256(ALBUM), photo.getString("sha256"));
        assertArrayEquals(ALBUM, get(base(approved) + "/photo/" + photoId, viewer).bytes);
        assertEquals("generated", awaitScene(base(approved), viewer, photoId).getString("source"));
        assertThrows(IOException.class, () -> server.stagePhonePhoto(roomId, "image/jpeg", new byte[]{1, 2, 3}));
    }

    @Test public void aOneTimeLanImportIsPreparedInIsolationBeforeReplacingTheConnectedPhone() throws Exception {
        JSONObject previous = grant();
        String oldRoom = base(previous), oldToken = previous.getString("phoneToken");
        assertThrows(IOException.class, () -> server.prepareImport("image/png", new byte[]{4, 5}));
        assertTrue(get(oldRoom + "/events", oldToken).json(200).getJSONObject("state").isNull("photo"));
        JSONObject imported = server.prepareImport("image/jpeg", ALBUM);
        assertTrue(get(oldRoom + "/events", oldToken).json(200).getJSONObject("state").isNull("photo"));
        assertEquals(403, get(base(imported) + "/events", oldToken).status);
        assertTrue(server.finishInvitation(imported.getString("id"), true));
        String viewer = imported.getString("viewerToken");
        JSONObject photo = get(base(imported) + "/events", viewer).json(200).getJSONObject("state").getJSONObject("photo");
        assertArrayEquals(ALBUM, get(base(imported) + "/photo/" + photo.getString("id"), viewer).bytes);
        assertEquals(404, get(oldRoom + "/events", oldToken).status);
    }

    @Test public void completedPhonesLoseTheirOriginalGrantsWhileAnotherPhonesInvitationStaysIsolated() throws Exception {
        JSONObject old = grant();
        String id = server.stagePhonePhoto(old.getString("id"), "image/jpeg", ALBUM).getJSONObject("state").getJSONObject("photo").getString("id");
        JSONObject next = server.invitePhone();
        server.retireRoom(old.getString("id"));
        assertEquals(404, get(base(old) + "/photo/" + id, old.getString("phoneToken")).status);
        assertEquals(404, get(base(old) + "/photo/" + id, old.getString("viewerToken")).status);
        assertTrue(server.finishInvitation(next.getString("id"), true));
        assertTrue(get(base(next) + "/events", next.getString("viewerToken")).json(200).getJSONObject("state").isNull("photo"));
    }

    @Test public void bundledPhoneUploadsOriginalAndReadsTheMatchingPackagedScene() throws Exception {
        assertEquals("pico-photo-portal", get("/api/health", null).json(200).getString("service"));
        assertEquals(308, get("/", null).status);
        assertEquals(308, get("/phone", null).status);
        for (String file : new String[]{"", "phone.css", "app.js", "room.js", "photos.js", "gestures.js"}) {
            Response result = get("/phone/" + file, null);
            assertEquals(200, result.status);
            if (file.endsWith(".js")) assertTrue(result.type.startsWith("text/javascript"));
            assertArrayEquals(Files.readAllBytes(root.resolve("web/phone").resolve(file.isEmpty() ? "index.html" : file)), result.bytes);
        }
        JSONObject grant = grant(), paired = pair(grant);
        String base = base(grant), viewer = grant.getString("viewerToken"), phone = paired.getString("phoneToken");
        assertFalse(paired.has("viewerToken"));
        assertTrue(grant.getString("phoneUrl").equals(server.origin() + "/phone/#s=" + paired.getString("id") + "&t=" + phone));
        assertTrue(grant.getString("id").equals(grant().getString("id")));
        JSONObject sample = get("/assets/catalog.json", null).json(200).getJSONArray("photos").getJSONObject(0);
        Response image = get(sample.getString("url"), null);
        assertEquals("image/jpeg", image.type);
        assertEquals(sample.getString("sha256"), DirectPhoto.sha256(image.bytes));
        JSONObject staged = stage(base, phone, image.bytes, false).getJSONObject("state");
        assertEquals("staged", staged.getString("phase"));
        JSONObject photo = staged.getJSONObject("photo");
        assertEquals(image.bytes.length, photo.getInt("bytes"));
        String id = photo.getString("id");
        assertArrayEquals(image.bytes, get(base + "/photo/" + id, viewer).bytes);
        Response head = request("HEAD", base + "/photo/" + id, phone, null, null, false);
        assertEquals(image.bytes.length, head.length);
        assertEquals(0, head.bytes.length);
        JSONObject job = awaitScene(base, viewer, id);
        assertEquals("sample", job.getString("source"));
        assertEquals(sample.getString("id"), job.getString("sampleId"));
        Path scene = root.resolve("assets/scenes").resolve(sample.getString("id"));
        for (String name : new String[]{"scene.json", "scene.splat"}) {
            assertArrayEquals(Files.readAllBytes(scene.resolve(name)), get(base + "/scene/" + id + "/" + name, viewer).bytes);
        }
        assertEquals(0, generated.get());
    }

    @Test public void chunkedAlbumUploadWakesWaitingViewerAndRestoresPlacedPhotoAfterReconnect() throws Exception {
        JSONObject grant = grant(), paired = pair(grant);
        String base = base(grant), viewer = grant.getString("viewerToken"), phone = paired.getString("phoneToken");
        CompletableFuture<JSONObject> listener = CompletableFuture.supplyAsync(() -> {
            try { return get(base + "/events?after=0&wait=3000", viewer).json(200); }
            catch (Exception failure) { throw new AssertionError(failure); }
        });
        JSONObject photo = stage(base, phone, ALBUM, true).getJSONObject("state").getJSONObject("photo");
        String id = photo.getString("id");
        assertEquals(24, photo.getInt("width"));
        assertEquals(16, photo.getInt("height"));
        assertEquals(DirectPhoto.sha256(ALBUM), photo.getString("sha256"));
        assertEquals("photo", listener.get(4, TimeUnit.SECONDS).getJSONArray("events").getJSONObject(0).getString("type"));
        assertEquals("generated", awaitScene(base, viewer, id).getString("source"));
        assertEquals(1, generated.get());
        assertEquals(64, get(base + "/scene/" + id + "/scene.splat", viewer).bytes.length);
        assertArrayEquals(ALBUM, get(base + "/photo/" + id, phone).bytes);
        long liftSeq = action(base, viewer, "lift", id, "gesture-1").getLong("seq");
        assertTrue(action(base, viewer, "lift", id, "gesture-1").getBoolean("duplicate"));
        assertEquals(409, post(base + "/actions", viewer, DirectHttp.object("type", "drop", "photoId", id, "operationId", "gesture-1")).status);
        action(base, phone, "move", id, "gesture-2");
        action(base, viewer, "drop", id, "gesture-3");
        JSONObject restored = get(base + "/events?after=" + liftSeq, pair(grant).getString("phoneToken")).json(200);
        assertEquals("placed", restored.getJSONObject("state").getString("phase"));
        assertEquals(2, restored.getJSONArray("events").length());
        assertEquals("staged", action(base, phone, "replay", id, "again").getJSONObject("state").getString("phase"));
        assertEquals("empty", action(base, viewer, "reset", id, "clear").getJSONObject("state").getString("phase"));
        assertEquals(404, get(base + "/photo/" + id, viewer).status);
        assertEquals(404, get(base + "/scene/" + id + "/scene.splat", phone).status);
    }

    @Test public void slowReconstructionCannotReplaceTheNextPhoto() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), exited = new CountDownLatch(1);
        restart((image, cancelled) -> {
            entered.countDown();
            boolean done = false;
            while (!done) {
                try { done = release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { /* Simulate native inference returning late after cancellation. */ }
            }
            assertTrue(cancelled.getAsBoolean());
            exited.countDown();
            return generatedFixture(image);
        }, 30_000);
        JSONObject grant = grant();
        String base = base(grant), phone = pair(grant).getString("phoneToken"), viewer = grant.getString("viewerToken");
        String old = stage(base, phone, ALBUM, false).getJSONObject("state").getJSONObject("photo").getString("id");
        post(base + "/reconstruct", viewer, DirectHttp.object("photoId", old)).json(202);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            String next = stage(base, phone, get("/assets/snow.jpg", null).bytes, false).getJSONObject("state").getJSONObject("photo").getString("id");
            release.countDown();
            assertTrue(exited.await(2, TimeUnit.SECONDS));
            assertEquals(404, get(base + "/scene/" + old + "/scene.splat", viewer).status);
            assertEquals(409, post(base + "/reconstruct", viewer, DirectHttp.object("photoId", old)).status);
            assertEquals(409, post(base + "/actions", phone, DirectHttp.object("type", "lift", "photoId", old)).status);
            assertEquals("sample", awaitScene(base, viewer, next).getString("source"));
        } finally { release.countDown(); }
    }

    @Test public void rejectsUnauthorizedRequestsUnlistedFilesAndOversizeOrAmbiguousBodies() throws Exception {
        JSONObject grant = grant();
        String base = base(grant), viewer = grant.getString("viewerToken"), phone = pair(grant).getString("phoneToken");
        for (String path : new String[]{"/web/phone/index.html", "/phone/%2e%2e/catalog.json", "/phone/missing.js",
                "/assets/room.webp", "/assets/scenes/waterfall/scene.splat", "/models/midas.tflite"}) assertEquals(404, get(path, null).status);
        assertEquals(403, get(base + "/events", null).status);
        assertEquals(403, get(base + "/events", "incorrect").status);
        assertEquals(403, request("POST", base + "/photo", viewer, ALBUM, "image/jpeg", false).status);
        assertEquals(415, request("POST", base + "/photo", phone, ALBUM, "image/png", false).status);
        assertEquals(415, request("POST", base + "/photo", phone, ALBUM, "text/plain", false).status);
        String header = "POST " + base + "/photo HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + phone + "\r\nContent-Type: image/jpeg\r\n";
        assertEquals(413, raw(null, header + "Content-Length: 12582913\r\n\r\n"));
        assertEquals(400, raw(null, header + "Content-Length: 9\r\nTransfer-Encoding: chunked\r\n\r\n"));
        assertEquals(403, raw(null, "POST /api/sessions HTTP/1.1\r\nHost: example.com\r\n\r\n"));
        assertEquals(200, raw(null, "GET /api/health HTTP/1.1\r\nHost: headset.local.\r\n\r\n"));
        assertEquals(403, raw(null, "POST /api/sessions HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: http://example.com\r\n\r\n"));
        assertEquals(403, request("DELETE", base, phone, null, null, false).status);
        assertEquals(204, request("DELETE", base, viewer, null, null, false).status);
        assertEquals(404, get(base + "/events", phone).status);
        assertEquals(404, post("/api/pair", null, DirectHttp.object("code", grant.getString("pairCode"))).status);
        assertFalse(grant.getString("id").equals(grant().getString("id")));
    }

    @Test public void expiryReleasesPollAndRejectsOldPairing() throws Exception {
        restart((bytes, cancelled) -> generatedFixture(bytes), 350);
        JSONObject grant = grant();
        String base = base(grant), phone = pair(grant).getString("phoneToken");
        assertEquals(404, get(base + "/events?after=0&wait=3000", phone).status);
        assertEquals(404, post("/api/pair", null, DirectHttp.object("code", grant.getString("pairCode"))).status);
        assertFalse(grant.getString("id").equals(grant().getString("id")));
    }

    @Test public void anotherNetworkSourceCanPairButCannotCreateAViewer() throws Exception {
        InetAddress other = null;
        Set<InetAddress> candidates = new LinkedHashSet<>();
        try { candidates.add(InetAddress.getLocalHost()); } catch (java.net.UnknownHostException ignored) {}
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp()) continue;
            candidates.addAll(Collections.list(network.getInetAddresses()));
        }
        for (InetAddress candidate : candidates) {
            if (!(candidate instanceof Inet4Address) || candidate.isLoopbackAddress() || !DirectServer.lanPeer(candidate)) continue;
            // VPNs and VM adapters may bind locally but route loopback traffic into a tunnel.
            try {
                if (raw(candidate, "GET /api/health HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n") == 200) {
                    other = candidate; break;
                }
            } catch (IOException unreachable) { /* Try a reachable local source. */ }
        }
        assumeTrue("Requires a second local network address", other != null);
        JSONObject grant = grant();
        assertEquals(403, raw(other, "POST /api/sessions HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\n\r\n"));
        String code = DirectHttp.object("code", grant.getString("pairCode")).toString();
        assertEquals(200, raw(other, "POST /api/pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: "
                + code.length() + "\r\n\r\n" + code));
    }

    private int raw(InetAddress source, String wire) throws IOException {
        try (Socket socket = new Socket()) {
            if (source != null) socket.bind(new InetSocketAddress(source, 0));
            socket.connect(new InetSocketAddress(LOCAL, server.port()), 2000);
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(wire.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String response = new String(read(socket.getInputStream()), StandardCharsets.US_ASCII);
            return Integer.parseInt(response.split(" ", 3)[1]);
        }
    }
}
