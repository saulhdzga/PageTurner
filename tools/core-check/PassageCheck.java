package dev.pageturner.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Plain {@code javac} harness for selection jumps.
 *
 * <p>Two questions matter and neither needs a device: does a selected phrase
 * land on the occurrence the reader meant, and does the phone accept only the
 * pushes it should? The plugin harness covers the plugin half of the second
 * one; this covers the app half, including the counter window.
 *
 * <p>Run through {@code tools/test-core.sh}. No JUnit by design.
 */
public final class PassageCheck {

    private static final String KEY_HEX =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        nearestOccurrenceWins();
        pageAnchorBeatsAudioAnchor();
        noAnchorTakesTheFirst();
        noMatchIsNoMovement();
        confidenceFloorIsTheSharedOne();
        envelopeRoundTrip();
        envelopeRejectsTampering();
        malformedEnvelopeIsNotAPayload();
        replayWindow();
        report();
    }

    // ------------------------------------------------------------- locate

    private static void nearestOccurrenceWins() {
        // The same phrase in unit 2 and unit 12. Anchor near the end: the
        // second occurrence is the reader's, not the first one in the book.
        List<String> units = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            units.add(i == 2 || i == 12
                    ? "the quick brown fox jumps over the lazy dog"
                    : "filler word number " + i + " goes here");
        }
        PageMatcher matcher = PageMatcher.of(units);

        PageMatcher.Range near = PassageLocator.locate(
                matcher, "the quick brown fox", 12);
        check("nearest occurrence wins over the first one",
                near != null && near.firstUnit == 12);
        check("exact selection reports full confidence",
                near != null && near.confidence == 1.0);

        PageMatcher.Range far = PassageLocator.locate(
                matcher, "the quick brown fox", 2);
        check("the same phrase follows a different anchor",
                far != null && far.firstUnit == 2);
    }

    private static void pageAnchorBeatsAudioAnchor() {
        // The selection's page is known and holds unit 3; audio has drifted to
        // unit 30. The page is where the reader selected, so it wins.
        check("selection page anchors when the page is known",
                PassageLocator.anchor(8, 8, 3, 30) == 3);
        check("audio anchors when the selection page is unknown",
                PassageLocator.anchor(8, 9, 3, 30) == 30);
        check("audio anchors when no page unit is held",
                PassageLocator.anchor(8, 8, -1, 30) == 30);
        check("no anchor at all stays negative",
                PassageLocator.anchor(0, 0, -1, -1) < 0);
    }

    private static void noAnchorTakesTheFirst() {
        List<String> units = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            units.add(i == 4 || i == 7 ? "a phrase that appears twice" : "other text");
        }
        PageMatcher matcher = PageMatcher.of(units);
        PageMatcher.Range range = PassageLocator.locate(
                matcher, "a phrase that appears twice", -1);
        check("without an anchor the first occurrence wins",
                range != null && range.firstUnit == 4);
    }

    private static void noMatchIsNoMovement() {
        PageMatcher matcher = PageMatcher.of(List.of(
                "one sentence here", "another sentence there"));
        check("an absent passage does not resolve",
                PassageLocator.locate(matcher, "words from another book entirely", 0) == null);
        check("an empty passage does not resolve",
                PassageLocator.locate(matcher, "   ", 0) == null);
        check("no matcher does not resolve",
                PassageLocator.locate(null, "one sentence here", 0) == null);
    }

    private static void confidenceFloorIsTheSharedOne() {
        check("the selection floor matches the re-anchor floor",
                PassageLocator.MIN_CONFIDENCE == Reanchor.MIN_CONFIDENCE
                        && PassageLocator.MIN_CONFIDENCE == 0.70);
    }

    // ------------------------------------------------------------- inbound

    private static void envelopeRoundTrip() {
        byte[] key = UdpAuth.hexToBytes(KEY_HEX);
        String payload = "seek {\"page\":12,\"pos0\":\"/body/x\","
                + "\"pos1\":\"/body/y\",\"text\":\"hola\"}";
        String wire = UdpAuth.envelope(key, 7, payload);

        UdpAuth.Envelope parsed = UdpAuth.parseEnvelope(wire);
        check("envelope parses", parsed != null);
        check("envelope keeps the counter", parsed != null && parsed.counter == 7);
        check("envelope keeps the payload",
                parsed != null && payload.equals(parsed.payload));
        check("envelope verifies with its key", UdpAuth.verify(key, parsed));
        check("envelope does not verify with another key",
                !UdpAuth.verify(UdpAuth.hexToBytes(
                        "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"),
                        parsed));
    }

    private static void envelopeRejectsTampering() {
        byte[] key = UdpAuth.hexToBytes(KEY_HEX);
        String wire = UdpAuth.envelope(key, 3, "seek {\"text\":\"one\"}");
        UdpAuth.Envelope parsed = UdpAuth.parseEnvelope(wire);
        check("tampered payload fails the MAC",
                !UdpAuth.verify(key, UdpAuth.parseEnvelope(
                        wire.replace("\"one\"", "\"two\""))));

        // Counter is inside the MAC: a captured datagram cannot be reissued
        // under a newer number.
        String renumbered = "pt1 4 " + parsed.mac + " " + parsed.payload;
        check("renumbered envelope fails the MAC",
                !UdpAuth.verify(key, UdpAuth.parseEnvelope(renumbered)));
    }

    private static void malformedEnvelopeIsNotAPayload() {
        check("plain command is not an envelope",
                UdpAuth.parseEnvelope("seek {\"text\":\"hi\"}") == null);
        check("short MAC is rejected",
                UdpAuth.parseEnvelope("pt1 1 abc payload") == null);
        check("non-numeric counter is rejected",
                UdpAuth.parseEnvelope("pt1 one " + repeat('a', 64) + " x") == null);
        check("zero counter is rejected",
                UdpAuth.parseEnvelope("pt1 0 " + repeat('a', 64) + " x") == null);
        check("counter past 2^53 is rejected",
                UdpAuth.parseEnvelope("pt1 9007199254740992 "
                        + repeat('a', 64) + " x") == null);
    }

    private static void replayWindow() {
        UdpAuth.ReplayWindow window = new UdpAuth.ReplayWindow(4);
        check("first counter accepted", window.accept("10.0.0.5", 10));
        check("same counter is a replay", !window.accept("10.0.0.5", 10));
        check("newer counter accepted", window.accept("10.0.0.5", 11));
        check("out-of-order inside the window accepted",
                window.accept("10.0.0.5", 8));
        check("the out-of-order counter cannot be reused",
                !window.accept("10.0.0.5", 8));
        check("counter older than the window is refused",
                !window.accept("10.0.0.5", 5));
        check("another host has its own window",
                window.accept("10.0.0.6", 1));
    }

    // --------------------------------------------------------------- utils

    private static String repeat(char value, int count) {
        byte[] bytes = new byte[count];
        for (int i = 0; i < count; i++) {
            bytes[i] = (byte) value;
        }
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
        }
        System.out.printf("%s %s%n", condition ? "PASS" : "FAIL", label);
    }

    private static void report() {
        System.out.printf("%d checks, %d failed%n", checks, failures);
        if (failures > 0) {
            System.exit(1);
        }
    }
}
