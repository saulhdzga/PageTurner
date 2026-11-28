package dev.pageturner.core;

/** Java-side interoperability contract for the Kotlin core module. */
public final class KotlinCoreInteropCheck {
    public static void main(String[] args) {
        require(OpdsLinks.NOT_READABLE == -1);
        require(OpdsLinks.rank(null) == 5);
        require(OpdsLinks.rank("\u0000\u001f") == 5);
        require(OpdsLinks.rank("\u00a0") == 10);
        require(OpdsLinks.rank(" AUDIO/MPEG ") == -1);

        require(PassageLocator.MIN_CONFIDENCE == Reanchor.MIN_CONFIDENCE);
        require(Resume.NO_UNIT == -1);
        require(Resume.startUnit(50, false, null, null, null) == -1);

        long[] starts = {0L, 1_500_000_000_000L, 3_000_000_000_000L};
        long[] ends = {1_500_000_000_000L, 3_000_000_000_000L, 4_000_000_000_000L};
        require(Resume.startUnit(100, false, starts, ends, null) == 2);

        Reanchor.Decision decision =
                new Reanchor.Decision(null, 1, 2, 0.9, null);
        require(decision.action == null && decision.corrected());

        Reanchor.SeekPlacement placement =
                new Reanchor.SeekPlacement(null, 1, 2, null);
        require(placement.audioAuthoritative());

        ResumeLocator.Start start =
                new ResumeLocator.Start(null, 0, 0, 0, 0, 0.0, null);
        require(start.approximate() && !start.resumable());
        require(new ResumeLocator.Placement(null, start).start == start);

        UdpAuth.Envelope envelope = new UdpAuth.Envelope(1L, null, null);
        require(!UdpAuth.verify(null, envelope));
        require(UdpAuth.KEY_BYTES == 32 && UdpAuth.WINDOW == 64);
        require(UdpAuth.isKeyHex("\uFF26".repeat(64)));
        require(UdpAuth.hexToBytes("\uFF26\uFF26")[0] == (byte) 0xff);

        try {
            UdpAuth.hexToBytes(null);
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            require("odd hex".equals(expected.getMessage()));
        }

        UdpAuth.ReplayWindow window = new UdpAuth.ReplayWindow(2);
        require(window.accept(null, 5));
        require(!window.accept(null, 5));
        require(window.accept(null, 4));
        require(!window.accept(null, 3));

        System.out.println("PASS KotlinCoreInteropCheck");
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError();
        }
    }
}
