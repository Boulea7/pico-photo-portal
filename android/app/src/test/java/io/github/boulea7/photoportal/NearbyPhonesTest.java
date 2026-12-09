package io.github.boulea7.photoportal;

import io.github.boulea7.photoportal.direct.DirectHost;
import io.github.boulea7.photoportal.direct.PhoneInvitationServer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class NearbyPhonesTest {
    private static final String LOOP = "127.0.0.1";

    private static RelayApi.Session session() throws Exception {
        return new RelayApi.Session("http://" + LOOP + ":8787", new JSONObject().put("id", "testRoom")
                .put("viewerToken", "testViewerGrant").put("phoneToken", "testPhoneGrant"));
    }

    private static HttpURLConnection open(String url) throws IOException {
        return (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
    }

    @Test public void reachablePhonesMustBePrivateUnicastPeersInTheActualPrefix() throws Exception {
        DirectHost.LanLink link = new DirectHost.LanLink(null, InetAddress.getByName("192.168.2.132"), 25);
        assertTrue(link.canReach(InetAddress.getByName("192.168.2.129")));
        for (String invalid : new String[]{"192.168.2.132", "192.168.2.127", "192.168.2.128", "192.168.2.255",
                "10.0.0.1", "224.0.0.251", "127.0.0.1", "8.8.8.8", "fd12::5"}) {
            assertFalse(link.canReach(InetAddress.getByName(invalid)));
        }
        assertTrue(new DirectHost.LanLink(null, InetAddress.getByName("fd12:3456::2"), 64).canReach(InetAddress.getByName("fd12:3456::8")));
        assertEquals("厨房手机", NearbyPhones.displayName("厨房\n\u202e手机", ""));
    }

    @Test public void approvedSenderSendsOnlyItsCurrentSelectionAndReceivesMatchingCommitReceipts() throws Exception {
        LinkedBlockingQueue<String> receipts = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Boolean> disconnected = new LinkedBlockingQueue<>();
        PhoneInvitationServer.Listener phoneUser = new PhoneInvitationServer.Listener() {
            public void requested(PhoneInvitationServer.Invitation invitation) { invitation.allow(); }
            public void finished(PhoneInvitationServer.Invitation invitation, int status) {}
            public void received(PhoneInvitationServer.Invitation invitation, String revision) { receipts.add(revision); }
            public void disconnected(PhoneInvitationServer.Invitation invitation) { disconnected.add(true); }
        };
        InetAddress loop = InetAddress.getByName(LOOP);
        try (PhoneInvitationServer sender = new PhoneInvitationServer(loop, loop::equals, phoneUser)) {
            String origin = "http://" + LOOP + ":" + sender.port();
            String token = new NearbyPhones.Request().exchange(open(origin + "/v1/connect"), session(), "测试 PICO", new JSONArray());
            assertNotNull(token);
            NearbyPhonePull pull = new NearbyPhonePull(null, origin, token);
            List<String> images = new ArrayList<>();
            NearbyPhonePull.Receiver stage = (mime, bytes) -> {
                assertEquals("image/jpeg", mime);
                images.add(new String(bytes, StandardCharsets.UTF_8));
                return new JSONObject().put("state", new JSONObject().put("photo", new JSONObject()
                        .put("id", "stored" + images.size()).put("bytes", bytes.length)));
            };
            pull.step(stage);
            assertTrue(images.isEmpty());
            sender.publish("a", "image/jpeg", new byte[]{'A'});
            pull.step(stage);
            assertEquals("a", receipts.poll(1, TimeUnit.SECONDS));
            pull.step(stage);
            sender.publish("b", "image/jpeg", new byte[]{'B'});
            pull.step(stage);
            assertEquals("b", receipts.poll(1, TimeUnit.SECONDS));
            assertEquals(Arrays.asList("A", "B"), images);
            assertTrue(receipts.isEmpty());
            pull.close(Runnable::run, true);
            assertEquals(Boolean.TRUE, disconnected.poll(1, TimeUnit.SECONDS));
            assertThrows(IOException.class, () -> pull.step(stage));
            NearbyPhonePull revoked = new NearbyPhonePull(null, origin, token);
            assertEquals(403, assertThrows(RelayApi.StatusException.class, () -> revoked.step(stage)).status);
            revoked.close();
        }
    }

    private static final class Exchange {
        final String method, path, body;
        final Map<String, String> headers = new HashMap<>();
        final OutputStream output;

        Exchange(Socket socket) throws IOException {
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            output = socket.getOutputStream();
            String[] requestLine = in.readLine().split(" ");
            method = requestLine[0];
            path = requestLine[1];
            String line;
            while (!(line = in.readLine()).isEmpty()) {
                int split = line.indexOf(':');
                headers.put(line.substring(0, split).toLowerCase(Locale.ROOT), line.substring(split + 1).trim());
            }
            byte[] bytes = new byte[Integer.parseInt(headers.getOrDefault("content-length", "0"))];
            in.readFully(bytes);
            body = new String(bytes, StandardCharsets.UTF_8);
        }

        void reply(int status, String body, String... headers) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append(" Fixture\r\n");
            for (String header : headers) head.append(header).append("\r\n");
            head.append("Content-Length: ").append(bytes.length).append("\r\nConnection: close\r\n\r\n");
            output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            output.write(bytes);
        }
    }

    private interface Action { void respond(Exchange request) throws Exception; }

    private static final class LoopbackPhone implements AutoCloseable {
        final ServerSocket listener;
        final String origin;
        final Thread thread;
        volatile Throwable failure;

        LoopbackPhone(Action action) throws IOException {
            listener = new ServerSocket(0, 4, InetAddress.getByName(LOOP));
            origin = "http://" + LOOP + ":" + listener.getLocalPort();
            thread = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket socket = listener.accept()) {
                        socket.setSoTimeout(2000);
                        action.respond(new Exchange(socket));
                    } catch (Throwable problem) {
                        if (!listener.isClosed()) failure = problem;
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        @Override public void close() throws Exception {
            listener.close();
            thread.join(1500);
            if (failure != null) throw new AssertionError(failure);
        }
    }

    @Test public void lostAcknowledgmentRetriesOnlyTheReceiptAndFailedLocalStagesAreNeverAcknowledged() throws Exception {
        AtomicInteger reads = new AtomicInteger(), acks = new AtomicInteger(), stages = new AtomicInteger();
        try (LoopbackPhone phone = new LoopbackPhone(request -> {
            assertEquals("Bearer testPullGrant", request.headers.get("authorization"));
            if (request.path.equals("/v1/photo")) {
                reads.incrementAndGet();
                if ("\"one\"".equals(request.headers.get("if-none-match"))) request.reply(304, "");
                else request.reply(200, "AB", "ETag: \"one\"", "Content-Type: image/png");
            } else {
                assertEquals("/v1/ack", request.path);
                assertEquals("one", new JSONObject(request.body).getString("revision"));
                request.reply(acks.incrementAndGet() == 1 ? 503 : 204, "");
            }
        })) {
            NearbyPhonePull pull = new NearbyPhonePull(null, phone.origin, "testPullGrant");
            assertThrows(IOException.class, () -> pull.step((mime, bytes) -> { throw new IOException("storage unavailable"); }));
            assertEquals(0, acks.get());
            NearbyPhonePull.Receiver receiver = (mime, bytes) -> {
                stages.incrementAndGet();
                return new JSONObject("{\"state\":{\"photo\":{\"id\":\"one\",\"bytes\":2}}}");
            };
            assertThrows(RelayApi.StatusException.class, () -> pull.step(receiver));
            pull.step(receiver);
            assertEquals(2, reads.get());
            assertEquals(2, acks.get());
            pull.step(receiver);
            assertEquals(1, stages.get());
            assertEquals(2, acks.get());
            pull.close();
        }
    }

    @Test public void invitationsNeverFollowRedirectsAndOlderPushReceiversStayCompatible() throws Exception {
        AtomicInteger redirected = new AtomicInteger();
        try (LoopbackPhone phone = new LoopbackPhone(request -> {
            if (request.path.equals("/redirect")) { request.reply(307, "", "Location: /push"); return; }
            assertEquals("/push", request.path);
            redirected.incrementAndGet();
            JSONObject invitation = new JSONObject(request.body);
            assertEquals("pull", invitation.getString("delivery"));
            assertFalse(invitation.has("viewerToken"));
            request.reply(200, "{\"status\":\"accepted\"}");
        })) {
            RelayApi.Session grant = session();
            NearbyPhones.Request invite = new NearbyPhones.Request();
            assertEquals(307, assertThrows(RelayApi.StatusException.class,
                    () -> invite.exchange(open(phone.origin + "/redirect"), grant, "PICO", new JSONArray())).status);
            assertEquals(0, redirected.get());
            assertNull(invite.exchange(open(phone.origin + "/push"), grant, "PICO", new JSONArray()));
            assertEquals(1, redirected.get());
        }
    }

    @Test public void publicBrowserEntriesRequireAWorkingPhoneApiAndNeverIncludePrivateRoomDetails() throws Exception {
        AtomicInteger mode = new AtomicInteger();
        String html = "<link href=\"./nearby.css\"><script src=\"./nearby.js\"></script>";
        try (LoopbackPhone mac = new LoopbackPhone(request -> {
            assertNull(request.headers.get("authorization"));
            if (request.path.equals("/api/health")) {
                request.reply(200, mode.get() == 3 ? "{\"service\":\"pico-photo-portal\",\"nearby\":null}" : "{\"service\":\"pico-photo-portal\"}");
            } else if (request.path.equals("/nearby/") && request.method.equals("HEAD")) {
                request.reply(200, "", "Content-Type: text/html; charset=utf-8", "X-Photo-Portal-Nearby: " + (mode.get() == 2 ? "1" : "0"));
            } else if (request.path.equals("/api/nearby")) {
                assertEquals("GET", request.method);
                request.reply(mode.get() == 0 ? 404 : 405, "{\"error\":\"method_not_allowed\"}");
            } else {
                assertEquals("/nearby/", request.path);
                request.reply(200, html, "Content-Type: text/html");
            }
        })) {
            InetAddress ip = InetAddress.getByName(LOOP);
            int port = mac.listener.getLocalPort();
            assertNull(BrowserSenderPage.verify(null, ip, port, null));
            mode.set(1);
            assertEquals(mac.origin + "/nearby/", BrowserSenderPage.verify(null, ip, port, null));
            mode.set(2);
            assertEquals(mac.origin + "/nearby/", BrowserSenderPage.verify(null, ip, port, null));
            mode.set(3);
            assertNull(BrowserSenderPage.verify(null, ip, port, null));
        }
        assertEquals("Family-Mac.local", BrowserSenderPage.localName("Family-Mac.local.".getBytes(StandardCharsets.US_ASCII)));
        for (String unsafe : new String[]{"public.example", "a.local/private", "a.local?token=x", "-a.local", "a@b.local", "a.b.local"}) {
            assertNull(BrowserSenderPage.localName(unsafe.getBytes(StandardCharsets.US_ASCII)));
        }
    }

    private static JSONObject rosterRow(String id, int port, String route) throws Exception {
        return new JSONObject().put("id", id).put("name", "同名手机").put("service", "同名手机")
                .put("port", port).put("path", route);
    }

    @Test public void namedBookmarkUsesOnlyTheVerifiedServiceOnTheSameLinkWithItsExactHostnameAndPort() throws Exception {
        DirectHost.LanLink link = new DirectHost.LanLink(null, InetAddress.getByName("192.168.20.100"), 24);
        byte[] name = "portal-test.local.".getBytes(StandardCharsets.US_ASCII);
        BrowserPhoneDirectory.Host announced = new BrowserPhoneDirectory.Host(null, InetAddress.getByName("192.168.20.6"), 8791, "verified page", name);
        BrowserPhoneDirectory.Host otherLink = new BrowserPhoneDirectory.Host(null, InetAddress.getByName("192.168.21.6"), 8791, "other link", name);
        BrowserPhoneDirectory.Host otherPort = new BrowserPhoneDirectory.Host(null, InetAddress.getByName("192.168.20.7"), 8787, "other port", name);
        List<BrowserPhoneDirectory.Host> entries = Arrays.asList(otherLink, otherPort, announced);
        assertSame(announced, BrowserPhoneDirectory.announcedHost(link, entries, "PORTAL-TEST.LOCAL", 8791));
        assertNull(BrowserPhoneDirectory.announcedHost(link, entries, "similar.local", 8791));
        assertNull(BrowserPhoneDirectory.announcedHost(link, entries, "portal-test.local", 8792));
        BrowserPhoneDirectory.Host conflict = new BrowserPhoneDirectory.Host(null, InetAddress.getByName("192.168.20.9"), 8791, "duplicate", name);
        assertThrows(IOException.class,() -> BrowserPhoneDirectory.announcedHost(link, Arrays.asList(announced,conflict), "portal-test.local", 8791));
    }

    @Test public void aReusedIpCanOnlyVerifyItsCurrentPublicBonjourName() throws Exception {
        AtomicReference<String> published = new AtomicReference<>("First-Mac.local");
        try (LoopbackPhone mac = new LoopbackPhone(request -> {
            if (request.path.equals("/api/health")) {
                JSONObject info = new JSONObject().put("service", "pico-photo-portal").put("nearby", "/nearby/");
                if (published.get() != null) info.put("nearbyHost", published.get());
                request.reply(200, info.toString());
            } else {
                assertEquals("/nearby/", request.path);
                request.reply(200, "", "Content-Type: text/html");
            }
        })) {
            InetAddress ip = InetAddress.getByName(LOOP);
            assertNotNull(BrowserSenderPage.verify(null, ip, mac.listener.getLocalPort(), null, "FIRST-MAC.local"));
            published.set("Another-Mac.local");
            assertNull(BrowserSenderPage.verify(null, ip, mac.listener.getLocalPort(), null, "First-Mac.local"));
            published.set(null);
            assertNotNull(BrowserSenderPage.verify(null, ip, mac.listener.getLocalPort(), null, "First-Mac.local"));
        }
    }

    @Test public void targetedBonjourQueryAcceptsOnlyTheCurrentNamesUnexpiredCompressedReply() throws Exception {
        String name = "portal-test.local";
        byte[] question = LocalBonjourName.question(name, 45321, 1);
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        buffer.write(question);
        java.io.DataOutputStream out = new java.io.DataOutputStream(buffer);
        out.writeShort(0xc00c); out.writeShort(1); out.writeShort(1); out.writeInt(120); out.writeShort(4);
        out.write(new byte[]{(byte) 192, (byte) 168, 20, 6});
        byte[] reply = buffer.toByteArray();
        reply[2] = (byte) 0x84; reply[7] = 1;
        assertEquals(InetAddress.getByName("192.168.20.6"), LocalBonjourName.answer(reply,reply.length,name,45321,1));
        assertNull(LocalBonjourName.answer(reply,reply.length,name,42,1));
        assertNull(LocalBonjourName.answer(reply,reply.length,"Other.local",45321,1));
        assertNull(LocalBonjourName.answer(reply,reply.length,name,45321,28));
        assertNull(LocalBonjourName.answer(reply,reply.length-2,name,45321,1));
        reply[question.length+9] = 0;
        assertNull(LocalBonjourName.answer(reply,reply.length,name,45321,1));
        reply[question.length+1] = (byte)question.length;
        assertNull(LocalBonjourName.answer(reply,reply.length,name,45321,1));
    }

    @Test public void fixedPortDirectoriesPreserveBothSameNamedPhonesAndOnlyExposeScopedRoutes() throws Exception {
        String first = "abcdefghijklmnopqrstuvwx", second = "ABCDEFGHIJKLMNOPQRSTUVWX";
        String prefix = "/api/nearby/phones/";
        JSONArray rows = new JSONArray().put(rosterRow(first, 41901, prefix + first))
                .put(rosterRow(second, 41902, prefix + second))
                .put(rosterRow(first, 41903, "http://example.invalid/v1/connect"))
                .put(rosterRow(second, 41904, prefix + first)).put(rosterRow(first, 0, prefix + first));
        AtomicInteger inactive = new AtomicInteger();
        try (LoopbackPhone mac = new LoopbackPhone(request -> {
            assertEquals("GET", request.method);
            assertEquals("/api/nearby/phones", request.path);
            assertNull(request.headers.get("authorization"));
            request.reply(200, new JSONObject().put("version", 1).put("phones", inactive.get() == 0 ? rows : new JSONArray()).toString());
        })) {
            BrowserPhoneDirectory.Host host = new BrowserPhoneDirectory.Host(null, InetAddress.getByName(LOOP), mac.listener.getLocalPort(), mac.origin + "/nearby/");
            List<NearbyPhones.Phone> phones = BrowserPhoneDirectory.read(host);
            assertEquals(2, phones.size());
            assertEquals(phones.get(0).name, phones.get(1).name);
            assertFalse(phones.get(0).sameEndpoint(phones.get(1)));
            assertNotEquals(phones.get(0).key, phones.get(1).key);
            assertEquals(mac.listener.getLocalPort(), phones.get(0).port);
            assertEquals(41901, phones.get(0).servicePort);
            assertTrue(phones.get(0).sameDirectoryRow(BrowserPhoneDirectory.read(host).get(0)));
            inactive.incrementAndGet();
            assertTrue(BrowserPhoneDirectory.read(host).isEmpty());
        }
        assertEquals("http://studio.local:8791", BrowserPhoneDirectory.normalize("studio.local:8791/nearby/"));
        for (String bad : new String[]{"https://studio.local/", "http://public.example/", "127.0.0.1:8791",
                "http://10.0.0.1/phone/", "http://10.0.0.1/nearby/?x=y", "http://x@10.0.0.1/", "http://10.0.0.1/#x"}) {
            assertThrows(IllegalArgumentException.class, () -> BrowserPhoneDirectory.normalize(bad));
        }
    }

    @Test public void fixedPortPhotoSurvivesTheBrowserClosingImmediatelyAfterItsOriginalWasAcknowledged() throws Exception {
        String id = "abcdefghijklmnopqrstuvwx", route = "/api/nearby/phones/" + id;
        String testGrant = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        AtomicInteger reads = new AtomicInteger(), acknowledgments = new AtomicInteger(), ends = new AtomicInteger();
        AtomicReference<HeldPhonePhoto.Frame> stored = new AtomicReference<>();
        Path receiver = Files.createTempDirectory("portal-received-");
        try (LoopbackPhone mac = new LoopbackPhone(request -> {
            if (request.path.equals(route + "/v1/connect")) {
                assertEquals("POST", request.method);
                assertFalse(new JSONObject(request.body).has("viewerToken"));
                request.reply(200, new JSONObject().put("status", "accepted").put("delivery", "pull").put("singlePhoto", true)
                        .put("pullToken", testGrant).toString());
            } else {
                assertEquals("Bearer " + testGrant, request.headers.get("authorization"));
                if (request.path.equals(route + "/v1/photo")) {
                    if (acknowledgments.get() > 0) { request.reply(410, ""); return; }
                    reads.incrementAndGet();
                    request.reply(200, "AB", "ETag: \"revision1\"", "Content-Type: image/png");
                } else if (request.path.equals(route + "/v1/ack")) {
                    assertEquals("revision1", new JSONObject(request.body).getString("revision"));
                    assertArrayEquals(new byte[]{'A', 'B'}, Files.readAllBytes(new java.io.File(stored.get().photo.image).toPath()));
                    acknowledgments.incrementAndGet();
                    request.reply(204, "");
                } else {
                    assertEquals(route + "/v1/disconnect", request.path);
                    ends.incrementAndGet();
                    request.reply(204, "");
                }
            }
        })) {
            NearbyPhones.Request request = new NearbyPhones.Request();
            String token = request.exchange(open(mac.origin + route + "/v1/connect"), session(), "PICO", new JSONArray());
            assertTrue(request.singlePhoto());
            NearbyPhonePull pull = new NearbyPhonePull(null, mac.origin, route, token, request.singlePhoto());
            assertTrue(pull.step((mime, bytes) -> {
                JSONObject receipt = new JSONObject("{\"seq\":1,\"state\":{\"phase\":\"staged\",\"photo\":{\"id\":\"stored\",\"bytes\":2}}}");
                stored.set(StoredPhonePhoto.save(receiver.toFile(), "room", receipt, bytes, 42));
                return receipt;
            }));
            pull.close(Runnable::run, true);
            assertEquals(1, ends.get());
            assertEquals(1, reads.get());
            assertEquals(1, acknowledgments.get());
            assertTrue(pull.singlePhoto);
            assertThrows(IllegalArgumentException.class, () -> new NearbyPhonePull(null, mac.origin, "/other", token, true));
        }
        Path image = new java.io.File(stored.get().photo.image).toPath();
        assertArrayEquals(new byte[]{'A', 'B'}, Files.readAllBytes(image));
        Files.delete(image);
        Files.delete(image.getParent());
        Files.delete(receiver);
    }

    @Test public void onlyTheNewestCompleteCandidateIsPublishedAfterTheOriginalHandReleases() {
        HeldPhonePhoto queue = new HeldPhonePhoto();
        HeldPhonePhoto.Frame first = frame("A"), second = frame("B"), third = frame("C");
        assertFalse(queue.defer(first));
        queue.hold();
        assertTrue(queue.defer(second));
        assertTrue(queue.defer(third));
        assertNull(queue.pending("B"));
        queue.pending("C").photo = third.photo.withGeometry("C-geometry");
        assertTrue(queue.held());
        assertEquals("C-geometry", queue.release().photo.geometry);
        assertFalse(queue.held());
        assertNull(queue.release());
    }

    private static HeldPhonePhoto.Frame frame(String id) {
        return new HeldPhonePhoto.Frame(new PortalPhoto(id, id, "image", null, false, 7, id), 1, new JSONObject());
    }
}
