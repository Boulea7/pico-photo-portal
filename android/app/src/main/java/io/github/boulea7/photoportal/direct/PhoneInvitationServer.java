package io.github.boulea7.photoportal.direct;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static io.github.boulea7.photoportal.direct.DirectHttp.Failure;
import static io.github.boulea7.photoportal.direct.DirectHttp.Reply;
import static io.github.boulea7.photoportal.direct.DirectHttp.Request;
import static io.github.boulea7.photoportal.direct.DirectHttp.object;

/** Receives a foreground invitation and serves only the current selection to the explicitly approved peer. */
public final class PhoneInvitationServer implements AutoCloseable {
    public interface Listener {
        void requested(Invitation invitation);
        void finished(Invitation invitation, int status);
        void received(Invitation invitation, String revision);
        default void disconnected(Invitation invitation) {}
    }

    public static final class Invitation {
        public final String headsetName, origin, id, phoneToken;
        public final boolean pull;
        private final InetAddress peer;
        private final String pullToken;
        private long acceptedAt;
        private volatile long lastSeen;
        private final CompletableFuture<Integer> decision = new CompletableFuture<>();

        private Invitation(JSONObject data, InetAddress peer) throws Failure {
            if (!(data.opt("version") instanceof Number version) || version.doubleValue() != 1
                    || !(data.opt("headsetName") instanceof String name)
                    || !(data.opt("origin") instanceof String endpoint)
                    || !(data.opt("id") instanceof String room) || !room.matches("[A-Za-z0-9_-]{1,128}")
                    || !(data.opt("phoneToken") instanceof String token) || !token.matches("[A-Za-z0-9._~-]{8,256}")) {
                throw new Failure(400, "invalid_invitation");
            }
            headsetName = name.trim();
            if (headsetName.isEmpty() || headsetName.codePointCount(0, headsetName.length()) > 64
                    || headsetName.codePoints().anyMatch(c -> Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT)) throw new Failure(400, "invalid_name");
            origin = peerOrigin(endpoint, peer);
            id = room;
            phoneToken = token;
            this.peer = peer;
            pull = "pull".equals(data.optString("delivery"));
            pullToken = pull ? DirectRoom.token(32) : null;
        }

        public boolean allow() { return decision.complete(200); }
        public void decline() { decision.complete(403); }

        private int await(int timeoutMs) throws InterruptedException {
            try {
                return decision.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expired) {
                decision.complete(408);
                return decision.getNow(408);
            } catch (ExecutionException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private final ServerSocket listener;
    private final Listener events;
    private final int timeoutMs;
    private final Predicate<InetAddress> sameNetwork;
    private volatile Invitation approved;
    private volatile boolean suspended;
    private Published photo;
    private final AtomicReference<Invitation> pending = new AtomicReference<>();
    private final Set<Socket> live = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 8, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> thread("phone-invitation-http", work));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, work -> thread("phone-invitation-timeout", work));

    public PhoneInvitationServer(InetAddress address, Predicate<InetAddress> sameNetwork, Listener events) throws IOException {
        this(address, sameNetwork, events, 45_000);
    }

    PhoneInvitationServer(InetAddress address, Predicate<InetAddress> sameNetwork, Listener events, int timeoutMs) throws IOException {
        if (!DirectServer.lanPeer(address) || address.isAnyLocalAddress()) throw new IOException("请连接 Wi-Fi");
        this.events = events;
        this.timeoutMs = timeoutMs;
        this.sameNetwork = sameNetwork;
        listener = new ServerSocket();
        try { listener.bind(new InetSocketAddress(address, 0), 8); }
        catch (IOException failure) { listener.close(); throw failure; }
        deadlines.setRemoveOnCancelPolicy(true);
        deadlines.scheduleWithFixedDelay(this::expireIdlePeer, 15, 15, TimeUnit.SECONDS);
        thread("phone-invitation-listener", this::accept).start();
    }

    public int port() { return listener.getLocalPort(); }

    private static final class Published {
        final String revision, mime;
        final byte[] bytes;
        boolean delivered, acknowledged;
        Published(String revision, String mime, byte[] bytes) {
            this.revision = revision; this.mime = mime; this.bytes = bytes;
        }
    }

    public synchronized void publish(String revision, String mime, byte[] bytes) {
        if (!revision.matches("[A-Za-z0-9_-]{1,96}") || !("image/jpeg".equals(mime) || "image/png".equals(mime) || "image/webp".equals(mime))
                || bytes.length == 0 || bytes.length > DirectAssets.PHOTO_LIMIT) throw new IllegalArgumentException("invalid_photo");
        if (photo == null || !photo.revision.equals(revision)) photo = new Published(revision, mime, bytes);
    }

    public synchronized void clearPhoto() { photo = null; }
    public void suspendPhoto(boolean value) { suspended = value; }

    private synchronized void expireIdlePeer() {
        Invitation grant = approved;
        if (grant == null) return;
        long now = System.nanoTime();
        if (now - grant.acceptedAt >= TimeUnit.MINUTES.toNanos(30)
                || grant.pull && !suspended && now - grant.lastSeen >= TimeUnit.SECONDS.toNanos(60)) release(grant);
    }

    private synchronized void release(Invitation grant) {
        if (approved != grant) return;
        approved = null;
        photo = null;
        events.disconnected(grant);
    }

    private static String peerOrigin(String endpoint, InetAddress peer) throws Failure {
        // The caller supplies the upload destination. Match a numeric literal to the actual TCP peer before showing consent.
        try {
            URI uri = URI.create(endpoint);
            String host = uri.getHost();
            if (!"http".equals(uri.getScheme()) || host == null || uri.getPort() < 1 || uri.getPort() > 65535
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) throw new IllegalArgumentException();
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            boolean numeric = host.contains(":") ? host.matches("[a-fA-F0-9:.]+") : host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
            if (!numeric || !DirectServer.lanPeer(peer) || !InetAddress.getByName(host).equals(peer)) {
                throw new Failure(403, "origin_mismatch");
            }
            String literal = peer.getHostAddress();
            if (literal.contains(":")) literal = "[" + literal.replace("%", "%25") + "]";
            return "http://" + literal + ":" + uri.getPort();
        } catch (IllegalArgumentException | java.net.UnknownHostException invalid) {
            throw new Failure(400, "invalid_origin");
        }
    }

    private static Thread thread(String name, Runnable runnable) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private void accept() {
        try {
            while (!listener.isClosed()) {
                Socket socket = listener.accept();
                live.add(socket);
                try {
                    if (!sameNetwork.test(socket.getInetAddress()) || listener.isClosed()) throw new RejectedExecutionException();
                    socket.setSoTimeout(4000);
                    workers.execute(() -> serve(socket));
                } catch (IOException | RejectedExecutionException unavailable) {
                    live.remove(socket);
                    closeSocket(socket);
                }
            }
        } catch (IOException stopped) { close(); }
    }

    private void serve(Socket socket) {
        Invitation invitation = null;
        Invitation previous = null;
        Published previousPhoto = null;
        ScheduledFuture<?> deadline = null;
        int delivered = 503;
        try (socket) {
            deadline = deadlines.schedule(() -> closeSocket(socket), timeoutMs + 5500L, TimeUnit.MILLISECONDS);
            Reply reply;
            try {
                Request request = new Request(socket);
                if (!request.query.isEmpty()) throw new Failure(404, "not_found");
                if (request.headers.containsKey("origin")) throw new Failure(403, "native_peer_required");
                if (request.path.equals("/v1/photo") || request.path.equals("/v1/ack") || request.path.equals("/v1/disconnect")) {
                    servePhoto(request);
                    return;
                }
                if (!request.path.equals("/v1/connect")) throw new Failure(404, "not_found");
                request.require("POST");
                Invitation offer = new Invitation(request.json(), socket.getInetAddress());
                if (suspended || !pending.compareAndSet(null, offer)) throw new Failure(409, "busy");
                invitation = offer;
                if (listener.isClosed()) throw new Failure(403, "sharing_stopped");
                events.requested(offer);
                int decision = offer.await(timeoutMs);
                if (decision == 200) {
                    synchronized (this) {
                        if (listener.isClosed() || suspended) throw new Failure(403, "sharing_stopped");
                        previous = approved;
                        previousPhoto = photo;
                        photo = null;
                        offer.acceptedAt = offer.lastSeen = System.nanoTime();
                        approved = offer;
                    }
                    reply = Reply.json(200, offer.pull ? object("status", "accepted", "delivery", "pull", "pullToken", offer.pullToken)
                            : object("status", "accepted"));
                } else {
                    reply = Reply.json(decision, object("status", decision == 408 ? "timeout" : "declined"));
                }
            } catch (Failure failure) {
                reply = Reply.json(failure.status, object("error", failure.getMessage()));
            } catch (SocketTimeoutException timeout) {
                reply = Reply.json(408, object("status", "timeout"));
            }
            reply.write(socket.getOutputStream(), false);
            delivered = reply.status;
        } catch (IOException | InterruptedException | RejectedExecutionException stopped) {
            // A stopped listener or disconnected headset cannot receive an acceptance.
        } finally {
            if (deadline != null) deadline.cancel(false);
            live.remove(socket);
            if (invitation != null) {
                synchronized (this) {
                    if (delivered != 200 && approved == invitation && !listener.isClosed()) {
                        approved = previous;
                        photo = previousPhoto;
                    }
                }
                pending.compareAndSet(invitation, null);
                events.finished(invitation, delivered);
            }
        }
    }

    private void servePhoto(Request request) throws IOException {
        Invitation grant = approved;
        String auth = request.headers.getOrDefault("authorization", "");
        if (grant == null || !grant.pull || !grant.peer.equals(request.socket.getInetAddress())
                || !MessageDigest.isEqual(("Bearer " + grant.pullToken).getBytes(StandardCharsets.US_ASCII),
                auth.getBytes(StandardCharsets.US_ASCII))) throw new Failure(403, "unapproved");
        OutputStream output = request.socket.getOutputStream();
        grant.lastSeen = System.nanoTime();
        if (request.path.equals("/v1/disconnect")) {
            request.require("POST");
            request.noBody();
            release(grant);
            new Reply(204, "text/plain", new byte[0]).write(output, false);
            return;
        }
        if (request.path.equals("/v1/ack")) {
            request.require("POST");
            Object revision = request.json().opt("revision");
            if (!(revision instanceof String id) || !id.matches("[A-Za-z0-9_-]{1,96}")) throw new Failure(400, "invalid_revision");
            synchronized (this) {
                // A late receipt for the previous selection must never mark the current one as delivered.
                if (approved == grant && photo != null && photo.revision.equals(id) && !photo.acknowledged) {
                    if (!photo.delivered) throw new Failure(409, "photo_not_delivered");
                    photo.acknowledged = true;
                    events.received(grant, id);
                }
            }
            new Reply(204, "text/plain", new byte[0]).write(output, false);
            return;
        }
        request.require("GET");
        request.noBody();
        Published current;
        synchronized (this) {
            if (approved != grant) throw new Failure(403, "unapproved");
            current = suspended ? null : photo;
        }
        if (current == null) {
            new Reply(204, "text/plain", new byte[0]).write(output, false);
            return;
        }
        String etag = "\"" + current.revision + "\"";
        boolean unchanged = etag.equals(request.headers.get("if-none-match"));
        String headers = "HTTP/1.1 " + (unchanged ? "304 Not Modified" : "200 OK")
                + "\r\nConnection: close\r\nCache-Control: no-store\r\nCross-Origin-Resource-Policy: same-origin\r\nETag: " + etag
                + "\r\nContent-Type: " + current.mime + "\r\nContent-Length: " + current.bytes.length + "\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (!unchanged) output.write(current.bytes);
        output.flush();
        if (!unchanged) synchronized (this) { current.delivered = true; }
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        try { listener.close(); } catch (IOException ignored) {}
        approved = null;
        clearPhoto();
        Invitation offer = pending.get();
        if (offer != null) offer.decline();
        for (Socket socket : live) closeSocket(socket);
        workers.shutdownNow();
        deadlines.shutdownNow();
    }
}
