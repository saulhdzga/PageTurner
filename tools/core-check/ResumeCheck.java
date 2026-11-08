package dev.pageturner.core;

/**
 * Plain {@code javac} harness for the percentage-to-unit mapping.
 *
 * <p>No JUnit by design: the project has none, and this checks arithmetic that
 * can be verified without Android or a device. Run it through
 * {@code tools/test-core.sh}. A failed check prints FAIL with the expectation
 * and exits non-zero, so it can gate a commit like any test.
 *
 * <p>The fixture is a hundred one-second units in paragraphs of four, which
 * makes the expected snap points obvious: 41% is unit 41, in the paragraph
 * starting at unit 40.
 */
public final class ResumeCheck {

    private static final int UNITS = 100;
    private static final long UNIT_MS = 1000L;
    private static final int PARAGRAPH_UNITS = 4;

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        begins();
        snapsToParagraph();
        degrades();
        System.out.println();
        System.out.println(failures == 0
                ? "PASS " + checks + " checks"
                : "FAIL " + failures + " of " + checks + " checks");
        if (failures > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------- positions

    private static void begins() {
        Fixture f = new Fixture(UNITS);

        check("0% starts at the first unit",
                Resume.startUnit(0, false, f.starts, f.ends, f.keys) == 0);
        check("negative percent starts at the first unit",
                Resume.startUnit(-5, false, f.starts, f.ends, f.keys) == 0);
        check("1% starts inside the first paragraph",
                Resume.startUnit(1, false, f.starts, f.ends, f.keys) == 0);
        check("finished starts at the first unit even at 99%",
                Resume.startUnit(99, true, f.starts, f.ends, f.keys) == 0);

        check("41% maps to unit 41, first of its paragraph",
                Resume.startUnit(41, false, f.starts, f.ends, f.keys) == 40);
        check("99% maps to unit 99, first of its paragraph",
                Resume.startUnit(99, false, f.starts, f.ends, f.keys) == 96);
        check("100% clamps to the last paragraph",
                Resume.startUnit(100, false, f.starts, f.ends, f.keys) == 96);
        check("a percent past 100 clamps to the end",
                Resume.startUnit(250, false, f.starts, f.ends, f.keys) == 96);

        // A target exactly on a paragraph boundary must not walk back into the
        // previous paragraph.
        check("exact paragraph boundary stays on that paragraph",
                Resume.startUnit(40, false, f.starts, f.ends, f.keys) == 40);
        check("exact unit boundary stays in its paragraph",
                Resume.startUnit(6, false, f.starts, f.ends, f.keys) == 4);
    }

    private static void snapsToParagraph() {
        Fixture f = new Fixture(UNITS);
        // 66% is unit 66, inside the paragraph that starts at 64.
        check("paragraph snap walks back over several units",
                Resume.startUnit(66, false, f.starts, f.ends, f.keys) == 64);

        // Without paragraph metadata the closest unit is the honest answer.
        check("no paragraph keys leaves the closest unit",
                Resume.startUnit(41, false, f.starts, f.ends, null) == 41);

        // Keys shorter than the array cannot be trusted; same fallback.
        long[] shortKeys = new long[10];
        check("partial paragraph keys do not snap",
                Resume.startUnit(41, false, f.starts, f.ends, shortKeys) == 41);
    }

    // -------------------------------------------------------------- fallbacks

    private static void degrades() {
        Fixture empty = new Fixture(0);
        check("no units returns NO_UNIT",
                Resume.startUnit(41, false, empty.starts, empty.ends, empty.keys)
                        == Resume.NO_UNIT);
        check("null arrays return NO_UNIT",
                Resume.startUnit(41, false, null, null, null) == Resume.NO_UNIT);

        Fixture single = new Fixture(1);
        check("single unit returns 0 at 50%",
                Resume.startUnit(50, false, single.starts, single.ends, single.keys) == 0);
        check("single unit returns 0 when finished",
                Resume.startUnit(100, true, single.starts, single.ends, single.keys) == 0);

        // A truncated alignment can have enough arrays but no duration.
        long[] starts = {0, 0, 0};
        long[] ends = {0, 0, 0};
        check("zero-length timings start at the beginning",
                Resume.startUnit(41, false, starts, ends, null) == 0);

        // Starts are non-decreasing; the last end is the total duration, so a
        // target beyond it cannot escape the array.
        long[] pastStarts = {0, 1000};
        long[] pastEnds = {1000, 2000};
        check("target past the audio clamps to the last unit",
                Resume.startUnit(100, false, pastStarts, pastEnds, null) == 1);
    }

    // --------------------------------------------------------------- helpers

    private static void check(String label, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("ok   " + label);
        } else {
            failures++;
            System.out.println("FAIL " + label);
        }
    }

    /** Parallel timing and paragraph arrays for {@code count} one-second units. */
    private static final class Fixture {
        final long[] starts;
        final long[] ends;
        final long[] keys;

        Fixture(int count) {
            starts = new long[count];
            ends = new long[count];
            keys = new long[count];
            for (int i = 0; i < count; i++) {
                starts[i] = i * UNIT_MS;
                ends[i] = (i + 1) * UNIT_MS;
                keys[i] = i / PARAGRAPH_UNITS;
            }
        }
    }
}
