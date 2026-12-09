package io.github.boulea7.photoportal.direct;

import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static io.github.boulea7.photoportal.direct.DirectHttp.Failure;
import static io.github.boulea7.photoportal.direct.DirectHttp.Reply;
import static io.github.boulea7.photoportal.direct.DirectHttp.Request;
import static io.github.boulea7.photoportal.direct.DirectHttp.object;

/** HTTP service used by the real headset client and the remote phone browser. */
final class DirectServer implements AutoCloseable {
    private final InetAddress address;
    private final DirectAssets assets;
    private final DirectAssets.Generator generator;
    private final ServerSocket listener;
    private final Set<Socket> live = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, r -> thread("direct-timeout", r));
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> thread("direct-http", r));
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> thread("direct-scene", r));
    private final Semaphore uploads = new Semaphore(2), downloads = new Semaphore(3, true);
    private final long lifetimeMs;
    private final Map<InetAddress, Integer> attempts = new HashMap<>();
    private int totalAttempts;
    private long attemptWindow;
    private DirectRoom room;
    private DirectRoom invitation;
    private volatile boolean closed;

    DirectServer(InetAddress address, int port, DirectAssets assets, DirectAssets.Generator generator) throws IOException {
        this(address, port, assets, generator, 30 * 60_000L);
    }

    DirectServer(InetAddress address, int port, DirectAssets assets, DirectAssets.Generator generator, long lifetimeMs) throws IOException {
        this.address = address;
        this.assets = assets;
        this.generator = generator;
        this.lifetimeMs = lifetimeMs;
        if (!lanPeer(address) || address.isAnyLocalAddress()) throw new IOException("需要可共享的局域网地址");
        listener = new ServerSocket();
        try {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(address, port), 16);
        } catch (IOException unavailable) {
            listener.close();
            throw unavailable;
        }
        timer.setRemoveOnCancelPolicy(true);
        timer.scheduleWithFixedDelay(this::expire, 2, 2, TimeUnit.SECONDS);
        thread("direct-listener", this::accept).start();
    }

    String origin() {
        String ip = address.getHostAddress();
        return "http://" + (ip.contains(":") ? "[" + ip + "]" : ip) + ":" + port();
    }

    int port() { return listener.getLocalPort(); }

    static boolean lanPeer(InetAddress ip) {
        if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress()) return true;
        byte[] raw = ip.getAddress();
        if (raw.length == 16) return (raw[0] & 0xfe) == 0xfc;
        return raw.length == 4 && raw[0] == 100 && (raw[1] & 0xc0) == 0x40;
    }

    private static Thread thread(String name, Runnable work) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    private void accept() {
        try {
            while (!closed) {
                Socket socket = listener.accept();
                live.add(socket);
                try {
                    if (closed || !lanPeer(socket.getInetAddress())) throw new RejectedExecutionException();
                    socket.setSoTimeout(12_000);
                    requests.execute(() -> serve(socket));
                } catch (IOException | RejectedExecutionException unavailable) {
                    live.remove(socket);
                    closeSocket(socket);
                }
            }
        } catch (IOException stopped) {
            close();
        }
    }

    private void serve(Socket socket) {
        ScheduledFuture<?> deadline = null;
        boolean downloading = false, head = false;
        try {
            // Socket read timeouts cover inactivity. This also bounds slow request headers and blocked writes.
            deadline = timer.schedule(() -> closeSocket(socket), 55, TimeUnit.SECONDS);
            Reply reply;
            try {
                Request request = new Request(socket);
                head = request.method.equals("HEAD");
                validateOrigin(request);
                if (request.isRead()) request.noBody();
                if (request.isRead() && (request.path.startsWith("/assets/") || request.path.contains("/photo/")
                        || request.path.contains("/scene/"))) {
                    // A freshly opened album requests all sample thumbnails at once.
                    try {
                        if (!downloads.tryAcquire(5, TimeUnit.SECONDS)) throw new Failure(429, "too_many_downloads");
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new Failure(503, "server_stopped");
                    }
                    downloading = true;
                }
                reply = route(request);
            } catch (Failure failure) {
                reply = Reply.json(failure.status, object("error", failure.getMessage()));
            } catch (SocketTimeoutException timeout) {
                reply = Reply.json(408, object("error", "request_timeout"));
            } catch (EOFException disconnected) {
                return;
            } catch (IOException | RuntimeException unavailable) {
                reply = Reply.json(500, object("error", "internal_error"));
            }
            reply.write(socket.getOutputStream(), head);
        } catch (IOException | RejectedExecutionException interrupted) {
            // The phone navigated away or the user stopped sharing.
        } finally {
            if (downloading) downloads.release();
            if (deadline != null) deadline.cancel(false);
            live.remove(socket);
            closeSocket(socket);
        }
    }

    private void validateOrigin(Request req) throws Failure {
        String authority = req.headers.get("host");
        if (authority == null || authority.isEmpty() || authority.matches(".*[\\s/@?#\\\\].*")) throw new Failure(400, "invalid_host");
        URI target;
        try { target = URI.create("http://" + authority); }
        catch (IllegalArgumentException invalid) { throw new Failure(400, "invalid_host"); }
        String host = target.getHost();
        if (host == null || target.getPort() > 65535 || target.getPort() == 0) throw new Failure(400, "invalid_host");
        host = host.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        // A literal private address also permits emulator/NAT port forwarding. Never resolve arbitrary Host names.
        boolean localName = host.equals("localhost") || host.endsWith(".local");
        if (!localName) {
            boolean literal = host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || host.matches("\\[[a-f0-9:]+\\]");
            if (!literal) throw new Failure(403, "invalid_host");
            try {
                if (host.startsWith("[")) {
                    if (!lanPeer(InetAddress.getByName(host))) throw new Failure(403, "invalid_host");
                } else {
                    String[] numbers = host.split("\\.");
                    byte[] bytes = new byte[4];
                    for (int i = 0; i < 4; i++) {
                        int value = Integer.parseInt(numbers[i]);
                        if (value > 255) throw new Failure(403, "invalid_host");
                        bytes[i] = (byte) value;
                    }
                    if (!lanPeer(InetAddress.getByAddress(bytes))) throw new Failure(403, "invalid_host");
                }
            } catch (java.net.UnknownHostException invalid) { throw new Failure(403, "invalid_host"); }
        }
        String origin = req.headers.get("origin");
        if (origin != null && !origin.equalsIgnoreCase("http://" + authority)) throw new Failure(403, "invalid_origin");
        if (!req.isRead() && "cross-site".equals(req.headers.get("sec-fetch-site"))) throw new Failure(403, "invalid_origin");
    }

    private Reply route(Request req) throws IOException {
        if (!req.path.startsWith("/api/")) {
            req.requireRead();
            return assets.publicFile(req.path);
        }
        if (req.path.equals("/api/health")) {
            req.require("GET");
            return Reply.json(200, object("service", "pico-photo-portal", "version", 1));
        }
        if (req.path.equals("/api/sessions")) {
            req.require("POST");
            req.noBody();
            // Only an app connecting from the headset's own bound address may create/read a viewer grant.
            if (!address.equals(req.socket.getInetAddress())) throw new Failure(403, "headset_required");
            return create();
        }
        if (req.path.equals("/api/pair")) {
            req.require("POST");
            limitPairing(req.socket.getInetAddress());
            JSONObject input = req.json();
            return Reply.json(200, current(null).pair(input.opt("code")));
        }
        String[] path = req.path.split("/", -1);
        if (path.length < 4 || path.length > 7 || !path[2].equals("sessions") || path[3].isEmpty()) {
            throw new Failure(404, "not_found");
        }
        DirectRoom session = current(path[3]);
        String role = session.role(req.headers.get("authorization"));
        if (path.length == 4) {
            req.require("DELETE");
            req.noBody();
            if (!role.equals("viewer")) throw new Failure(403, "viewer_required");
            session.close();
            return new Reply(204, "text/plain", new byte[0]);
        }
        if (path.length == 6 && path[4].equals("photo")) {
            req.requireRead();
            return session.original(path[5]);
        }
        if (path.length == 7 && path[4].equals("scene")) {
            req.requireRead();
            return session.scene(path[5], path[6]);
        }
        if (path.length != 5) throw new Failure(404, "not_found");
        switch (path[4]) {
            case "events" -> {
                req.require("GET");
                return Reply.json(200, session.poll(req.number("after", -1, 9_007_199_254_740_991L),
                        req.number("wait", 0, 20_000)));
            }
            case "actions" -> {
                req.require("POST");
                return Reply.json(200, session.action(role, req.json()));
            }
            case "reconstruct" -> {
                req.require("POST");
                return session.reconstruct(req.json().opt("photoId"));
            }
            case "photo" -> {
                req.require("POST");
                if (!role.equals("phone")) throw new Failure(403, "phone_required");
                String mime = req.mime();
                if (!(mime.equals("image/jpeg") || mime.equals("image/png") || mime.equals("image/webp"))) {
                    throw new Failure(415, "unsupported_image_type");
                }
                if (!uploads.tryAcquire()) throw new Failure(429, "too_many_uploads");
                try {
                    long version = session.beginUpload();
                    DirectPhoto photo = new DirectPhoto(req.body(DirectAssets.PHOTO_LIMIT), mime);
                    return Reply.json(200, session.stage(version, photo));
                } finally { uploads.release(); }
            }
            default -> throw new Failure(404, "not_found");
        }
    }

    private synchronized Reply create() throws Failure {
        if (closed) throw new Failure(503, "server_stopped");
        expire();
        if (room == null) room = new DirectRoom(assets, generator, worker, lifetimeMs);
        return Reply.json(201, room.grant(origin()));
    }

    // A phone can verify and upload immediately after accepting. Its grant must never expose the previous room.
    JSONObject invitePhone() throws Failure { return createInvitation(null); }

    JSONObject prepareImport(String mime, byte[] image) throws Failure {
        if (image.length > DirectAssets.PHOTO_LIMIT) throw new Failure(413, "image_too_large");
        return createInvitation(new DirectPhoto(image, mime));
    }

    private synchronized JSONObject createInvitation(DirectPhoto imported) throws Failure {
        if (closed) throw new Failure(503, "server_stopped");
        if (invitation != null) invitation.close();
        invitation = new DirectRoom(assets, generator, worker, lifetimeMs);
        if (imported != null) invitation.stage(invitation.beginUpload(), imported);
        return invitation.grant(origin());
    }

    synchronized boolean finishInvitation(String id, boolean accepted) {
        expire();
        if (invitation == null || !invitation.id.equals(id)) return false;
        if (accepted) {
            if (room != null) room.close();
            room = invitation;
        } else {
            invitation.close();
        }
        invitation = null;
        return true;
    }

    synchronized void retireRoom(String id) {
        if (room != null && room.id.equals(id)) { room.close(); room = null; }
    }

    JSONObject stagePhonePhoto(String id, String mime, byte[] image) throws Failure {
        DirectRoom destination;
        synchronized (this) {
            // Only an approved room may receive a pulled selection. An old worker cannot cross into a new pairing.
            destination = current(id);
            if (room != destination) throw new Failure(403, "invitation_not_approved");
        }
        if (image.length > DirectAssets.PHOTO_LIMIT) throw new Failure(413, "image_too_large");
        long version = destination.beginUpload();
        return destination.stage(version, new DirectPhoto(image, mime));
    }

    private synchronized DirectRoom current(String id) throws Failure {
        expire();
        if (invitation != null && invitation.id.equals(id)) return invitation;
        if (room == null || (id != null && !id.equals(room.id))) throw new Failure(404, "session_not_found");
        return room;
    }

    private synchronized void expire() {
        if (room != null && !room.alive()) { room.close(); room = null; }
        if (invitation != null && !invitation.alive()) { invitation.close(); invitation = null; }
    }

    private synchronized void limitPairing(InetAddress peer) throws Failure {
        long now = System.nanoTime();
        if (attemptWindow == 0 || now - attemptWindow >= TimeUnit.MINUTES.toNanos(1)) {
            attempts.clear();
            totalAttempts = 0;
            attemptWindow = now;
        }
        int count = attempts.getOrDefault(peer, 0);
        if (count >= 24 || totalAttempts >= 120) throw new Failure(429, "too_many_attempts");
        attempts.put(peer, count + 1);
        totalAttempts++;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (room != null) { room.close(); room = null; }
        if (invitation != null) { invitation.close(); invitation = null; }
        try { listener.close(); } catch (IOException ignored) {}
        for (Socket socket : live) closeSocket(socket);
        requests.shutdownNow();
        worker.shutdownNow();
        timer.shutdownNow();
    }
}
