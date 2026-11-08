package dev.pageturner.core;

/**
 * Maps a saved reading percentage onto the sentence where playback should
 * start.
 *
 * <p>The percentage describes a place in the EPUB; the alignment is a list of
 * sentence timings in the audio. Both follow the same text order, so a
 * percentage of the book is a legitimate estimate for the same percentage of
 * the narration. Treating it as anything more precise would be a lie: there is
 * no text quote in {@link ProgressEntry}, only a number.
 *
 * <p>The estimate lands in the middle of a sentence, and starting there would
 * speak from the middle of a thought. The result is therefore snapped back to
 * the first sentence of the paragraph that contains it. A time outside the
 * audio is clamped to a real unit, and a booking marked finished starts over
 * rather than resuming at the last sentence.
 *
 * <p>Pure on purpose: no Android, no clock, no I/O. {@code tools/test-core.sh}
 * covers the arithmetic and its edges without a device.
 */
public final class Resume {

    /** Returned when there is no unit to start at. */
    public static final int NO_UNIT = -1;

    private Resume() {
    }

    /**
     * First unit to start at for a saved reading position.
     *
     * @param percent        reading progress, 0..100; larger values are
     *                       clamped, and 0 means "no position"
     * @param finished       KOReader recorded the book as finished, so its
     *                       position is the end rather than where reading
     *                       paused
     * @param unitStartsMs   start of every unit, non-decreasing
     * @param unitEndsMs     end of every unit; the last one is the duration
     * @param paragraphKeys  paragraph identity per unit, equal for the units of
     *                       one paragraph and different between paragraphs, or
     *                       {@code null} when the alignment carries no
     *                       paragraph data
     * @return a valid unit index, or {@link #NO_UNIT} when there are no units
     */
    public static int startUnit(int percent, boolean finished,
                                long[] unitStartsMs, long[] unitEndsMs,
                                long[] paragraphKeys) {
        int count = count(unitStartsMs, unitEndsMs);
        if (count == 0) {
            return NO_UNIT;
        }
        if (finished || percent <= 0) {
            // A finished book has no unfinished place to return to, and no
            // progress is the same as having just opened the book.
            return 0;
        }

        int pct = Math.min(100, percent);
        long totalMs = unitEndsMs[count - 1];
        if (totalMs <= 0) {
            // Timings that do not span any time are as useful as no alignment.
            return 0;
        }

        // Split the multiplication so a long audiobook cannot overflow.
        long targetMs = (totalMs / 100) * pct + (totalMs % 100) * pct / 100;

        // Last unit whose start is not past the target: the sentence being
        // spoken at that moment. Past the end, this stays on the last unit.
        int at = 0;
        for (int i = 1; i < count; i++) {
            if (unitStartsMs[i] > targetMs) {
                break;
            }
            at = i;
        }
        return firstOfParagraph(at, paragraphKeys, count);
    }

    /**
     * Walks back to the first unit of the paragraph holding {@code unit}.
     *
     * <p>Without paragraph keys the closest sentence is still a valid start;
     * guessing a boundary from text would be exactly the kind of inference
     * this helper exists to avoid.
     */
    private static int firstOfParagraph(int unit, long[] keys, int count) {
        if (keys == null || keys.length < count) {
            return unit;
        }
        int first = unit;
        while (first > 0 && keys[first - 1] == keys[first]) {
            first--;
        }
        return first;
    }

    private static int count(long[] starts, long[] ends) {
        if (starts == null || ends == null) {
            return 0;
        }
        return Math.min(starts.length, ends.length);
    }
}
