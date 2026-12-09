package io.github.boulea7.photoportal;

import io.github.boulea7.photoportal.direct.DirectHost;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** One link-scoped A/AAAA query for the user's exact Bonjour name on devices with incomplete .local resolution. */
final class LocalBonjourName {
    static InetAddress resolve(DirectHost.LanLink link, String name) throws IOException {
        if (BrowserSenderPage.localName(name.getBytes(StandardCharsets.US_ASCII)) == null) return null;
        int type = link.address instanceof Inet4Address ? 1 : 28;
        int id = ThreadLocalRandom.current().nextInt(1, 65536);
        NetworkInterface iface = NetworkInterface.getByInetAddress(link.address);
        if (iface == null) return null;
        InetAddress group = type == 1 ? InetAddress.getByName("224.0.0.251")
                : Inet6Address.getByAddress(null, InetAddress.getByName("ff02::fb").getAddress(), iface);
        try (MulticastSocket socket = new MulticastSocket(null)) {
            link.network.bindSocket(socket);
            socket.bind(new InetSocketAddress(link.address, 0));
            socket.setNetworkInterface(iface);
            socket.setTimeToLive(255);
            byte[] query = question(name, id, type);
            socket.send(new DatagramPacket(query, query.length, group, 5353));
            // An ephemeral source port asks for an ordinary unicast DNS reply. No multicast-group join is necessary.
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1300);
            byte[] data = new byte[4096];
            while (System.nanoTime() < deadline) {
                socket.setSoTimeout(Math.max(1, (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                DatagramPacket packet = new DatagramPacket(data, data.length);
                try { socket.receive(packet); } catch (SocketTimeoutException unavailable) { return null; }
                if (packet.getPort() != 5353 || !link.canReach(packet.getAddress())) continue;
                InetAddress address = answer(data, packet.getLength(), name, id, type);
                if (packet.getAddress().equals(address)) return address;
            }
        }
        return null;
    }

    static byte[] question(String name, int id, int type) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(id); out.writeShort(0); out.writeShort(1);
        out.writeShort(0); out.writeShort(0); out.writeShort(0);
        for (String label : name.split("\\.")) {
            byte[] value = label.getBytes(StandardCharsets.US_ASCII);
            out.writeByte(value.length); out.write(value);
        }
        out.writeByte(0); out.writeShort(type); out.writeShort(1);
        return bytes.toByteArray();
    }

    private static int u16(byte[] data, int offset) {
        return ((data[offset] & 255) << 8) | (data[offset + 1] & 255);
    }

    private static String readName(byte[] data, int length, int[] position) throws IOException {
        int at = position[0];
        boolean jumped = false;
        StringBuilder name = new StringBuilder();
        for (int steps = 0; steps < 128 && at < length; steps++) {
            int size = data[at++] & 255;
            if (size == 0) {
                if (!jumped) position[0] = at;
                return name.toString();
            }
            if ((size & 0xc0) == 0xc0) {
                if (at >= length) break;
                if (!jumped) position[0] = at + 1;
                int pointer = ((size & 63) << 8) | (data[at] & 255);
                if (pointer < 12 || pointer >= at - 1) break;
                at = pointer;
                jumped = true;
                continue;
            }
            if (size > 63 || at + size > length || name.length() + size >= 254) break;
            if (name.length() > 0) name.append('.');
            name.append(new String(data, at, size, StandardCharsets.US_ASCII));
            at += size;
        }
        throw new IOException("无效的 Bonjour 名称");
    }

    static InetAddress answer(byte[] data, int length, String name, int id, int type) {
        if (length < 12 || length > data.length || u16(data, 0) != id || (u16(data, 2) & 0xf80f) != 0x8000) return null;
        try {
            int[] offset = {12};
            for (int q = 0; q < u16(data, 4); q++) {
                readName(data, length, offset);
                offset[0] += 4;
            }
            int count = u16(data, 6) + u16(data, 8) + u16(data, 10);
            for (int i = 0; i < count; i++) {
                String owner = readName(data, length, offset);
                int at = offset[0];
                if (at + 10 > length) return null;
                int size = u16(data, at + 8);
                if (at + 10 + size > length) return null;
                if (name.equalsIgnoreCase(owner) && u16(data, at) == type && (u16(data, at + 2) & 0x7fff) == 1
                        && (u16(data, at + 4) != 0 || u16(data, at + 6) != 0) && size == (type == 1 ? 4 : 16)) {
                    return InetAddress.getByAddress(Arrays.copyOfRange(data, at + 10, at + 10 + size));
                }
                offset[0] = at + 10 + size;
            }
        } catch (IOException malformed) { }
        return null;
    }
}
