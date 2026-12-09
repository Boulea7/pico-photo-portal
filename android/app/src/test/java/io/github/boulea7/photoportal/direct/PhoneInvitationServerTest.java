package io.github.boulea7.photoportal.direct;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class PhoneInvitationServerTest {
    private InetAddress local;
    private PhoneInvitationServer server;
    private final BlockingQueue<PhoneInvitationServer.Invitation> prompts = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> receipts = new LinkedBlockingQueue<>();

    @Before public void start() throws Exception {
        local = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        serve(4000);
    }

    private void serve(int timeout) throws Exception {
        if (server != null) server.close();
        server = new PhoneInvitationServer(local, InetAddress::isLoopbackAddress, new PhoneInvitationServer.Listener() {
            public void requested(PhoneInvitationServer.Invitation invitation) { prompts.add(invitation); }
            public void finished(PhoneInvitationServer.Invitation invitation, int status) {}
            public void received(PhoneInvitationServer.Invitation invitation, String revision) { receipts.add(revision); }
            public void disconnected(PhoneInvitationServer.Invitation invitation) {}
        }, timeout);
    }

    @After public void stop() { server.close(); }

    private JSONObject offer(boolean pull) throws Exception {
        JSONObject data = new JSONObject().put("version", 1).put("headsetName", "客厅 PICO")
                .put("origin", "http://127.0.0.1:8787").put("id", DirectRoom.token(12)).put("phoneToken", DirectRoom.token(32));
        if (pull) data.put("delivery", "pull");
        return data;
    }

    private static class Reply {
        int status;
        String etag, mime;
        byte[] bytes;
        JSONObject json() throws Exception { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
    }

    private Reply request(String method, String path, String token, String etag, JSONObject data) throws Exception {
        URI target = URI.create("http://127.0.0.1:" + server.port() + path);
        HttpURLConnection conn = (HttpURLConnection) target.toURL().openConnection(Proxy.NO_PROXY);
        try {
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(6000);
            conn.setRequestMethod(method);
            if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token);
            if (etag != null) conn.setRequestProperty("If-None-Match", etag);
            if (data != null) {
                byte[] body = data.toString().getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = conn.getOutputStream()) { output.write(body); }
            }
            Reply reply = new Reply();
            reply.status = conn.getResponseCode();
            reply.etag = conn.getHeaderField("ETag");
            reply.mime = conn.getContentType();
            try (InputStream input = reply.status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                if (input != null) {
                    byte[] block = new byte[8192];
                    int n;
                    while ((n = input.read(block)) != -1) all.write(block, 0, n);
                }
                reply.bytes = all.toByteArray();
            }
            return reply;
        } finally { conn.disconnect(); }
    }

    private CompletableFuture<Reply> initiate(JSONObject offer) {
        return CompletableFuture.supplyAsync(() -> {
            try { return request("POST", "/v1/connect", null, null, offer); }
            catch (Exception failure) { throw new AssertionError(failure); }
        });
    }

    private PhoneInvitationServer.Invitation prompt() throws Exception {
        PhoneInvitationServer.Invitation offer = prompts.poll(2, TimeUnit.SECONDS);
        assertNotNull("A valid invitation must wait for a phone user", offer);
        return offer;
    }

    @Test public void onlyTheTcpPeerCanAskAndOnlyOnePromptCanBeActive() throws Exception {
        for (String invalid : new String[]{"http://127.0.0.2:8787", "http://device.local:8787", "http://127.0.0.1:8787/path"}) {
            int status = request("POST", "/v1/connect", null, null, offer(true).put("origin", invalid)).status;
            assertTrue(status == 400 || status == 403);
        }
        assertTrue(prompts.isEmpty());
        JSONObject data = offer(true);
        CompletableFuture<Reply> first = initiate(data);
        PhoneInvitationServer.Invitation waiting = prompt();
        assertFalse(first.isDone());
        assertEquals(409, request("POST", "/v1/connect", null, null, offer(true)).status);
        assertEquals(403, request("GET", "/v1/photo", data.getString("phoneToken"), null, null).status);
        waiting.decline();
        assertEquals(403, first.get(2, TimeUnit.SECONDS).status);
        assertTrue(receipts.isEmpty());
    }

    @Test public void consentExpiresAndLateApprovalCannotShare() throws Exception {
        serve(150);
        CompletableFuture<Reply> request = initiate(offer(true));
        PhoneInvitationServer.Invitation late = prompt();
        assertEquals(408, request.get(2, TimeUnit.SECONDS).status);
        assertFalse(late.allow());
        assertEquals(403, request("GET", "/v1/photo", null, null, null).status);
    }

    @Test public void pullTransfersOnlyCurrentSelectionAndRequiresItsMatchingReceipt() throws Exception {
        JSONObject data = offer(true);
        CompletableFuture<Reply> invitation = initiate(data);
        assertTrue(prompt().allow());
        Reply accepted = invitation.get(2, TimeUnit.SECONDS);
        assertEquals(200, accepted.status);
        assertEquals("accepted", accepted.json().getString("status"));
        assertEquals("pull", accepted.json().getString("delivery"));
        String token = accepted.json().getString("pullToken");
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        assertFalse(token.equals(data.getString("phoneToken")));
        assertEquals(204, request("GET", "/v1/photo", token, null, null).status);

        Path root = Paths.get("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("assets/waterfall.jpg"))) root = root.getParent();
        assertNotNull(root);
        byte[] one = Files.readAllBytes(root.resolve("assets/waterfall.jpg")), two = Files.readAllBytes(root.resolve("assets/autumn.jpg"));
        server.publish("one", "image/jpeg", one);
        assertEquals(409, request("POST", "/v1/ack", token, null, new JSONObject().put("revision", "one")).status);
        assertEquals(403, request("GET", "/v1/photo", data.getString("phoneToken"), null, null).status);
        Reply image = request("GET", "/v1/photo", token, null, null);
        assertEquals(200, image.status);
        assertEquals("image/jpeg", image.mime);
        assertEquals("\"one\"", image.etag);
        assertArrayEquals(one, image.bytes);
        Reply conditional = request("GET", "/v1/photo", token, image.etag, null);
        assertEquals(304, conditional.status);
        assertEquals(0, conditional.bytes.length);
        assertTrue(receipts.isEmpty());

        server.publish("two", "image/jpeg", two);
        assertEquals(204, request("POST", "/v1/ack", token, null, new JSONObject().put("revision", "one")).status);
        assertTrue(receipts.isEmpty());
        server.suspendPhoto(true);
        assertEquals(204, request("GET", "/v1/photo", token, null, null).status);
        server.suspendPhoto(false);
        Reply replaced = request("GET", "/v1/photo", token, image.etag, null);
        assertEquals("\"two\"", replaced.etag);
        assertArrayEquals(two, replaced.bytes);
        JSONObject ack = new JSONObject().put("revision", "two");
        assertEquals(204, request("POST", "/v1/ack", token, null, ack).status);
        assertEquals("two", receipts.poll(1, TimeUnit.SECONDS));
        assertEquals(204, request("POST", "/v1/ack", token, null, ack).status);
        assertTrue(receipts.isEmpty());
        server.clearPhoto();
        assertEquals(204, request("GET", "/v1/photo", token, null, null).status);
    }

    @Test public void olderHeadsetsReceiveThePushAgreementWithoutPullAccess() throws Exception {
        JSONObject data = offer(false);
        CompletableFuture<Reply> invitation = initiate(data);
        assertTrue(prompt().allow());
        Reply reply = invitation.get(2, TimeUnit.SECONDS);
        assertEquals(200, reply.status);
        assertEquals("accepted", reply.json().getString("status"));
        assertFalse(reply.json().has("pullToken"));
        assertEquals(403, request("GET", "/v1/photo", data.getString("phoneToken"), null, null).status);
    }

    @Test public void newConsentReplacesTheGrantAndDisconnectAllowsFreshPairing() throws Exception {
        CompletableFuture<Reply> first = initiate(offer(true));
        prompt().allow();
        String old = first.get(2, TimeUnit.SECONDS).json().getString("pullToken");
        CompletableFuture<Reply> declined = initiate(offer(true));
        prompt().decline();
        assertEquals(403, declined.get(2, TimeUnit.SECONDS).status);
        assertEquals(204, request("GET", "/v1/photo", old, null, null).status);
        CompletableFuture<Reply> replacement = initiate(offer(true));
        prompt().allow();
        String current = replacement.get(2, TimeUnit.SECONDS).json().getString("pullToken");
        assertNotEquals(old, current);
        assertEquals(403, request("POST", "/v1/disconnect", old, null, null).status);
        assertEquals(403, request("GET", "/v1/photo", old, null, null).status);
        assertEquals(204, request("POST", "/v1/disconnect", current, null, null).status);
        assertEquals(403, request("GET", "/v1/photo", current, null, null).status);
        CompletableFuture<Reply> fresh = initiate(offer(true));
        prompt().allow();
        assertEquals(200, fresh.get(2, TimeUnit.SECONDS).status);
    }
}
