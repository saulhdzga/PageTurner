package dev.pageturner.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Wire protocol for the KOReader page-turn plugin.
 *
 * Plain text UDP on {@link #PORT}. No framing, no auth, LAN only.
 */
public final class Protocol {

    public static final int PORT = 9099;

    public static final String CMD_PING = "ping";
    public static final String CMD_NEXT = "next";
    public static final String CMD_PREV = "prev";
    public static final String CMD_STATUS = "status";
    public static final String CMD_TEXT = "text";
    public static final String CMD_LIST = "list";
    public static final String CMD_LS = "ls";
    public static final String CMD_OPEN = "open";
    public static final String CMD_DIAG = "diag";
    public static final String CMD_PROGRESS = "progress";
    public static final String CMD_FETCH = "fetch";
    public static final String CMD_RM = "rm";

    public static final String REPLY_PONG = "pong";
    public static final String REPLY_OK = "ok";

    /** Page turns and pings answer in a couple of bytes. */
    private static final int MAX_REPLY = 64;
    /** JSON replies: `ls` over a full library is a few KB. */
    public static final int MAX_REPLY_JSON = 65535;
    private static final int READ_SLICE_MS = 120;

    private Protocol() {
    }

    /**
     * Send one command and wait for the reply.
     *
     * @return the trimmed reply, e.g. {@code "ok"} or {@code "pong"}
     * @throws IOException on network failure or timeout
     */
    public static String send(String host, String command, int timeoutMs) throws IOException {
        return request(host, command, timeoutMs, MAX_REPLY);
    }

    /**
     * Send one command and wait for a reply of up to {@code maxBytes}.
     *
     * <p>JSON commands need the larger buffer: a 64-byte datagram buffer
     * truncates {@code status} and silently mangles {@code ls}.
     */
    public static String request(String host, String command, int timeoutMs, int maxBytes)
            throws IOException {
        if (host == null || host.trim().isEmpty()) {
            throw new IOException("no host");
        }
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress address = InetAddress.getByName(host.trim());
            byte[] payload = command.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(payload, payload.length, address, PORT));

            byte[] buffer = new byte[Math.max(MAX_REPLY, maxBytes)];
            DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
            socket.receive(reply);
            return new String(reply.getData(), 0, reply.getLength(), StandardCharsets.UTF_8).trim();
        }
    }

    /**
     * True if the host answers a {@code ping} within the timeout.
     */
    public static boolean isAlive(String host, int timeoutMs) {
        try {
            return REPLY_PONG.equals(send(host, CMD_PING, timeoutMs));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Sweep a /24 for devices answering {@code ping}.
     *
     * <p>One socket, fire all probes, then collect replies until the deadline.
     * A per-probe socket/thread approach needs ~5 s for 254 hosts and is easy to
     * time out prematurely; this finishes in about {@code windowMs}.
     *
     * @param subnetPrefix e.g. {@code "192.168.1."}
     * @param windowMs     how long to keep listening for replies
     * @return responding addresses, sorted
     */
    public static List<String> scan(String subnetPrefix, int windowMs) {
        List<String> found = new ArrayList<>();
        if (subnetPrefix == null) {
            return found;
        }

        byte[] payload = CMD_PING.getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(READ_SLICE_MS);
            socket.setBroadcast(true);

            for (int i = 1; i <= 254; i++) {
                try {
                    InetAddress address = InetAddress.getByName(subnetPrefix + i);
                    socket.send(new DatagramPacket(payload, payload.length, address, PORT));
                } catch (IOException ignored) {
                    // unreachable address, keep sweeping
                }
            }

            long deadline = System.currentTimeMillis() + windowMs;
            byte[] buffer = new byte[MAX_REPLY];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(reply);
                    String text = new String(reply.getData(), 0, reply.getLength(),
                            StandardCharsets.UTF_8).trim();
                    if (REPLY_PONG.equals(text)) {
                        String host = reply.getAddress().getHostAddress();
                        if (!found.contains(host)) {
                            found.add(host);
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                    // no reply in this slice, keep listening until the deadline
                }
            }
        } catch (IOException e) {
            // return whatever was collected
        }

        Collections.sort(found);
        return found;
    }

    /**
     * Derive the /24 prefix from a local IPv4 address, e.g. 192.168.1.37 -> "192.168.1.".
     */
    public static String subnetPrefixFrom(String localIp) {
        if (localIp == null) {
            return null;
        }
        int lastDot = localIp.lastIndexOf('.');
        if (lastDot <= 0) {
            return null;
        }
        return localIp.substring(0, lastDot + 1);
    }
}
