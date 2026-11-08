package dev.pageturner.core;

import java.nio.charset.StandardCharsets;

/**
 * HMAC checks that do not need Android or the network.
 *
 * <p>The RFC 4231 vectors are the point: a Lua and Java implementation that
 * merely agree with each other can be wrong in the same way. The cross vectors
 * at the end are the same three cases the plugin harness and the Python
 * reference print, so the three can be compared byte for byte.
 */
public final class UdpAuthCheck {

    private static int failures;

    private UdpAuthCheck() {
    }

    public static void main(String[] args) {
        rfc4231("1", repeat(0x0b, 20), "Hi There",
                "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7");
        rfc4231("2", "Jefe".getBytes(StandardCharsets.UTF_8),
                "what do ya want for nothing?",
                "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
        rfc4231("3", repeat(0xaa, 20), repeat((byte) 0xdd, 50),
                "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe");
        byte[] key4 = new byte[25];
        for (int i = 0; i < key4.length; i++) {
            key4[i] = (byte) (i + 1);
        }
        rfc4231("4", key4, repeat((byte) 0xcd, 50),
                "82558a389a443c0ea4cc819899f2083a85f0faa3e578f8077a2e3ff46729665b");
        rfc4231("6", repeat(0xaa, 131),
                "Test Using Larger Than Block-Size Key - Hash Key First",
                "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54");
        rfc4231("7", repeat(0xaa, 131),
                "This is a test using a larger than block-size key and a larger "
                        + "than block-size data. The key needs to be hashed before "
                        + "being used by the HMAC algorithm.",
                "9b09ffa71b942fcb27635fbcd5b0e944bfdc63644f0713938a7f51535c3a35e2");

        byte[] key = UdpAuth.hexToBytes(
                "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        cross(1, "next", key);
        cross(2, "status", key);
        cross(4294967297L, "text", key);

        if (failures > 0) {
            System.out.println(failures + " check(s) failed");
            System.exit(1);
        }
    }

    private static void rfc4231(String label, byte[] key, String data, String expected) {
        rfc4231(label, key, data.getBytes(StandardCharsets.UTF_8), expected);
    }

    private static void rfc4231(String label, byte[] key, byte[] data, String expected) {
        String actual = UdpAuth.bytesToHex(UdpAuth.hmac(key, data));
        boolean ok = expected.equals(actual);
        System.out.println((ok ? "PASS" : "FAIL") + " RFC4231 " + label
                + (ok ? "" : " expected " + expected + " got " + actual));
        if (!ok) {
            failures++;
        }
    }

    private static void cross(long counter, String payload, byte[] key) {
        System.out.println("VECTOR " + counter + " " + payload + " "
                + UdpAuth.macHex(key, counter, payload));
        String wire = UdpAuth.envelope(key, counter, payload);
        String prefix = "pt1 " + Long.toUnsignedString(counter) + " ";
        if (!wire.startsWith(prefix) || !wire.endsWith(" " + payload)) {
            System.out.println("FAIL envelope " + counter);
            failures++;
        }
    }

    private static byte[] repeat(int value, int count) {
        return repeat((byte) value, count);
    }

    private static byte[] repeat(byte value, int count) {
        byte[] out = new byte[count];
        java.util.Arrays.fill(out, value);
        return out;
    }
}
