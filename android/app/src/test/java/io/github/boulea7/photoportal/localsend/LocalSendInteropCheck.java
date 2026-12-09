package io.github.boulea7.photoportal.localsend;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Run in an isolated LocalSend test network with an official sender and known fixture files. */
public final class LocalSendInteropCheck {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Usage: ORIGIN EXPECTED_FILE... or ORIGIN --deny");
        URL base = new URL(args[0]);
        try (LocalSendClient client = new LocalSendClient(path ->
                (HttpURLConnection) new URL(base, path).openConnection(Proxy.NO_PROXY))) {
            LocalSendClient.Peer peer = client.inspect();
            if (!peer.sharing) throw new AssertionError("Sender has not enabled Share via link");
            if (args[1].equals("--deny")) {
                try {
                    client.prepare(peer, null, null);
                    throw new AssertionError("A declined request returned a file list");
                } catch (LocalSendClient.Status e) {
                    if (e.code != 403) throw e;
                    System.out.println("Official sender declined before any file was requested.");
                }
                return;
            }
            LocalSendClient.Session session = client.prepare(peer, null, null);
            for (int i = 1; i < args.length; i++) {
                Path fixture = Path.of(args[i]);
                String name = fixture.getFileName().toString();
                LocalSendClient.Photo selected = session.photos.stream().filter(p -> p.name.equals(name)).findFirst().orElseThrow();
                byte[] data = client.download(session, selected);
                if (!Arrays.equals(data, Files.readAllBytes(fixture))) throw new AssertionError("Photo contents differ");
                System.out.println("Picked " + name + " from " + session.photos.size() + " available photos: " + data.length + " verified bytes.");
                if (i + 1 < args.length) session = client.prepare(peer, null, session);
            }
        }
    }
}
