package dev.pageturner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The authenticated datagram envelope shared with the KOReader plugin.
 *
 * <p>Wire format, client to plugin only:
 *
 * <pre>pt1 &lt;counter&gt; &lt;mac-hex&gt; &lt;payload&gt;</pre>
 *
 * <p>The MAC is HMAC-SHA256 over {@code "pt1\n<counter>\n<payload>"}. The
 * counter is inside the MAC input so it cannot be edited to slip past the
 * plugin's replay window, and the version is inside it so a later format
 * cannot be replayed as this one.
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
}
