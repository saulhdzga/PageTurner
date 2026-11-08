package dev.pageturner.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Wire protocol for the KOReader page-turn plugin.
 *
 * <p>Plain text UDP on {@link #PORT}, LAN only. Once a pairing key is installed
 * through {@link #setAuth}, every request is wrapped in the HMAC envelope
 * described by {@link UdpAuth}; discovery probes included, so a strict plugin
 * still answers a sweep.
 */
public final class Protocol {

    public static final int PORT = 9099;

    /** What the reader sees when the plugin refuses the signature. */
    public static final String AUTH_REJECTED = "Kindle rejected the command \u2014 re-pair";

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

    /**
     * Errno text that means the platform refused to let the datagram out:
     * no network, or an app policy (screen off on MIUI, radio off, MDM).
     * A Kindle that is merely unreachable answers with a timeout instead,
     * which is a real failure and is deliberately not listed here.
     */
    private static final String[] BLOCKED_TEXT = {
            "eperm", "operation not permitted",
            "eacces", "permission denied",
            "enetunreach", "network is unreachable",
            "enetdown", "network is down",
            "ehostunreach", "no route to host",
    };

    /**
     * A send the phone refused, as opposed to one the Kindle never answered.
     *
     * <p>Kept as its own type so callers do not have to parse a message to
     * tell an environmental block from a page that failed to turn.
     */
    public static final class NetworkBlockedException extends IOException {
        NetworkBlockedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The plugin refused the request's signature: wrong key, replayed counter,
     * or an unsigned packet while it is strict. Retrying this is pointless and
     * a retry loop would only hammer a device that will never agree.
     */
    public static final class AuthException extends IOException {
        AuthException() {
            super(AUTH_REJECTED);
        }
    }

    /**
     * Supplies the pairing key and the next counter.
     *
     * <p>The counter must be monotonic across process restarts; the app's
     * store starts a window above the persisted value so a crash cannot reuse
     * one the plugin has already seen. Returning a null key disables signing.
     */
    public interface Auth {
        byte[] key();

        long nextCounter();
    }

    private static volatile Auth auth;

    /** Installs the pairing key used by every subsequent request. */
    public static void setAuth(Auth value) {
        auth = value;
    }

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
     * Sends the one datagram that establishes the shared key.
     *
     * <p>This is deliberately unauthenticated: there is no key to sign with
     * yet. The plugin accepts it only while it has no key of its own, so an
     * attacker cannot silently replace an existing pairing.
     */
    public static String pair(String host, String keyHex, int timeoutMs) throws IOException {
        if (!UdpAuth.isKeyHex(keyHex)) {
            throw new IOException("pairing key must be 64 hex characters");
        }
        String command = "pair pt1 " + keyHex.toLowerCase(Locale.ROOT);
        return exchange(host, command, timeoutMs, MAX_REPLY, false);
    }

    /**
     * Send one command and wait for a reply of up to {@code maxBytes}.
     *
     * <p>JSON commands need the larger buffer: a 64-byte datagram buffer
     * truncates {@code status} and silently mangles {@code ls}.
     */
    public static String request(String host, String command, int timeoutMs, int maxBytes)
            throws IOException {
        return exchange(host, command, timeoutMs, maxBytes, true);
    }

    private static String exchange(String host, String command, int timeoutMs, int maxBytes,
                                   boolean signed) throws IOException {
        if (host == null || host.trim().isEmpty()) {
            throw new IOException("no host");
        }
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress address = InetAddress.getByName(host.trim());
            String wire = command;
            Auth current = signed ? auth : null;
            if (current != null) {
                byte[] key = current.key();
                if (key != null && key.length == UdpAuth.KEY_BYTES) {
                    wire = UdpAuth.envelope(key, current.nextCounter(), command);
                }
            }
            byte[] payload = wire.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(payload, payload.length, address, PORT));

            byte[] buffer = new byte[Math.max(MAX_REPLY, maxBytes)];
            DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
            socket.receive(reply);
            return new String(reply.getData(), 0, reply.getLength(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            if (blockedText(e.getMessage())) {
                throw new NetworkBlockedException(e.getMessage(), e);
            }
            throw e;
        }
    }

    /** True when a reply is the plugin refusing authentication. */
    public static boolean isAuthError(String reply) {
        if (reply == null) {
            return false;
        }
        String text = reply.toLowerCase(Locale.ROOT);
        return text.startsWith("error: auth") || text.startsWith("error: not paired")
                || text.startsWith("error: already paired");
    }

    /**
     * The exception a non-OK reply should become.
     *
     * <p>An auth refusal gets a stable, actionable message because the reader
     * cannot act on {@code error: auth failed}; every other reply keeps the
     * plugin's own wording.
     */
    public static IOException failure(String reply) {
        return isAuthError(reply) ? new AuthException() : new IOException(reply);
    }

    /** True when a failure came from authentication, not transport. */
    public static boolean isAuthFailure(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 4; depth++) {
            if (current instanceof AuthException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * True when a transport failure is the phone refusing network access rather
     * than the Kindle being unreachable or the command being wrong.
     *
     * <p>Read-along treats these as environmental: the screen going off is not
     * a broken page turn, so such failures must not count toward a retry cap.
     * The message is the marker, not the class: the platform raises this as a
     * {@link SocketException} on some builds and as a plain {@link IOException}
     * carrying the same errno text on others. A receive timeout ("Poll timed
     * out" / "Receive timed out") deliberately matches nothing here, so a dead
     * Kindle still counts against the cap.
     */
    public static boolean isNetworkBlocked(IOException e) {
        Throwable current = e;
        for (int depth = 0; current != null && depth < 4; depth++) {
            if (current instanceof NetworkBlockedException) {
                return true;
            }
            if (blockedText(current.getMessage())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean blockedText(String message) {
        if (message == null) {
            return false;
        }
        String text = message.toLowerCase(Locale.ROOT);
        for (String token : BLOCKED_TEXT) {
            if (text.contains(token)) {
                return true;
            }
        }
        return false;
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

            Auth current = auth;
            byte[] key = current == null ? null : current.key();
            for (int i = 1; i <= 254; i++) {
                try {
                    InetAddress address = InetAddress.getByName(subnetPrefix + i);
                    byte[] datagram = key != null && key.length == UdpAuth.KEY_BYTES
                            ? UdpAuth.envelope(key, current.nextCounter(), CMD_PING)
                                    .getBytes(StandardCharsets.UTF_8)
                            : payload;
                    socket.send(new DatagramPacket(datagram, datagram.length, address, PORT));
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
