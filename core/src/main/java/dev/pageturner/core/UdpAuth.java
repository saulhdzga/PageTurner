package dev.pageturner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The authenticated datagram envelope shared with the KOReader plugin.
 *
 * <p>Wire format, in both directions:
 *
 * <pre>pt1 &lt;counter&gt; &lt;mac-hex&gt; &lt;payload&gt;</pre>
 *
 * <p>The MAC is HMAC-SHA256 over {@code "pt1\n<counter>\n<payload>"}. The
 * counter is inside the MAC input so it cannot be edited to slip past the
 * plugin's replay window, and the version is inside it so a later format
 * cannot be replayed as this one.
 *
 * <p>Commands are normally signed client to plugin. A selection jump is the one
 * push the plugin sends to a phone listener, and it uses the same envelope and
 * the same counter rule; see {@link #parseEnvelope} and
 * {@link #ReplayWindow}.
 *
 * <p>Replies stay plain text. They carry no authority: a forged reply can
 * mislead the phone, but it cannot turn a page on the Kindle.
 */
public final class UdpAuth {

    /** 32 random bytes, the size of a SHA-256 key. */
    public static final int KEY_BYTES = 32;
    /** Accepted counters in the past, matching the plugin's window. */
    public static final int WINDOW = 64;

    private static final String PREFIX = "pt1";
    /** Same bound as the plugin: counters past 2^53 cannot be represented exactly. */
    private static final long MAX_COUNTER = 1L << 53;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private UdpAuth() {
    }

    /** A fresh pairing key. The caller owns it and must store it verbatim. */
    public static byte[] randomKey() {
        byte[] key = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public static String macInput(long counter, String payload) {
        return PREFIX + "\n" + Long.toUnsignedString(counter) + "\n" + payload;
    }

    /** The full datagram for one authenticated request. */
    public static String envelope(byte[] key, long counter, String payload) {
        return PREFIX + " " + Long.toUnsignedString(counter) + " "
                + macHex(key, counter, payload) + " " + payload;
    }

    public static String macHex(byte[] key, long counter, String payload) {
        return bytesToHex(hmac(key, macInput(counter, payload).getBytes(StandardCharsets.UTF_8)));
    }

    /** Raw HMAC, exposed for the RFC 4231 vector check. */
    public static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            // HmacSHA256 is mandatory on every Android API this app supports.
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** True when a stored preference is a usable 32-byte hex key. */
    public static boolean isKeyHex(String hex) {
        if (hex == null || hex.length() != KEY_BYTES * 2) {
            return false;
        }
        for (int i = 0; i < hex.length(); i++) {
            if (Character.digit(hex.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            throw new IllegalArgumentException("odd hex");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = Character.digit(hex.charAt(i * 2), 16);
            int low = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) {
                throw new IllegalArgumentException("bad hex");
            }
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }

    public static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(out);
    }

    /** First eight hex characters, enough to tell two keys apart in a log. */
    public static String fingerprint(String hex) {
        if (!isKeyHex(hex)) {
            return "none";
        }
        return hex.substring(0, 8).toLowerCase(Locale.ROOT);
    }

    /** Constant-time equality for two MAC hex strings. */
    public static boolean macEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(
                left.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                right.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    // ------------------------------------------------------- inbound pushes

    /**
     * A parsed {@code pt1 <counter> <mac> <payload>} datagram.
     *
     * <p>The app is normally the sender. Selection jumps invert that: the
     * plugin pushes {@code seek} to a listener the phone opened, and when a key
     * is paired the same envelope authenticates that direction. This type is the
     * receive side of the wire format documented above.
     */
    public static final class Envelope {
        public final long counter;
        public final String mac;
        public final String payload;

        Envelope(long counter, String mac, String payload) {
            this.counter = counter;
            this.mac = mac;
            this.payload = payload;
        }
    }

    /**
     * Parses a datagram that claims to be an envelope.
     *
     * <p>Returns null for anything that is not a well-formed envelope, and the
     * caller must treat a datagram that starts with {@code pt1} but does not
     * parse as an authentication failure, never as a plain command. That is the
     * plugin's rule, and both ends have to agree on it or a malformed packet
     * becomes an unauthenticated command.
     */
    public static Envelope parseEnvelope(String text) {
        if (text == null || !text.startsWith(PREFIX + " ")) {
            return null;
        }
        int first = PREFIX.length() + 1;
        int second = text.indexOf(' ', first);
        if (second < 0) {
            return null;
        }
        int third = text.indexOf(' ', second + 1);
        if (third < 0) {
            return null;
        }
        String counterText = text.substring(first, second);
        String mac = text.substring(second + 1, third);
        String payload = text.substring(third + 1);
        if (mac.length() != KEY_BYTES * 2) {
            return null;
        }
        for (int i = 0; i < mac.length(); i++) {
            if (Character.digit(mac.charAt(i), 16) < 0) {
                return null;
            }
        }
        if (counterText.isEmpty() || counterText.length() > 15) {
            return null;
        }
        long counter;
        try {
            counter = Long.parseLong(counterText);
        } catch (NumberFormatException e) {
            return null;
        }
        if (counter < 1 || counter >= MAX_COUNTER) {
            return null;
        }
        return new Envelope(counter, mac.toLowerCase(Locale.ROOT), payload);
    }

    /** True when the envelope's MAC matches the key over its own payload. */
    public static boolean verify(byte[] key, Envelope envelope) {
        if (key == null || key.length != KEY_BYTES || envelope == null) {
            return false;
        }
        return macEquals(macHex(key, envelope.counter, envelope.payload), envelope.mac);
    }

    /**
     * The receive-side replay window, per source host.
     *
     * <p>Counters are monotonic per sender, exactly as on the plugin. A
     * datagram that overtook a newer one is accepted once; anything already
     * seen, or older than {@code size}, is a replay. Not thread-safe: one
     * listener thread owns it.
     */
    public static final class ReplayWindow {

        private static final class Host {
            long highest;
            final Set<Long> seen = new HashSet<>();
        }

        private final int size;
        private final Map<String, Host> hosts = new HashMap<>();

        public ReplayWindow() {
            this(WINDOW);
        }

        public ReplayWindow(int size) {
            this.size = Math.max(1, size);
        }

        /** @return true when this counter has not been accepted before */
        public boolean accept(String host, long counter) {
            Host state = hosts.get(host);
            if (state == null) {
                state = new Host();
                hosts.put(host, state);
            }
            if (counter > state.highest) {
                state.highest = counter;
                state.seen.add(counter);
                long cutoff = counter - size;
                state.seen.removeIf(value -> value <= cutoff);
                return true;
            }
            if (counter <= state.highest - size) {
                return false;
            }
            return state.seen.add(counter);
        }
    }
}
