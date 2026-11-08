package dev.pageturner.core;

/**
 * Chooses the unit read-along should start at when the screen opens.
 *
 * <p>This is the initial-position half of the resume feature. The saved CWA
 * percentage is a position in the <em>text</em>, while the alignment is indexed
 * by <em>time</em>. Narration pace is not uniform — dialogue is faster than
 * prose — so the two percentages diverge, and on a real book the gap can be
 * hundreds of units. The Kindle knows better: it can report the words actually
 * on screen, and those words can be located in the alignment directly.
 *
 * <p>So the page wins whenever it can be trusted: the Kindle answered, it is on
 * the same book, the page has text, and the whole-book search reached
 * {@link #MIN_CONFIDENCE}. Otherwise the percentage is still a legitimate
 * estimate, and the result says so ({@link Start#approximate()}) so the UI can
 * call the position approximate instead of pretending to be exact.
 *
 * <p>The automatic re-anchor window is deliberately untouched: a ±10 unit
 * window is right for drift during playback, but it cannot repair a wrong start
 * of this size. This class only decides where the session begins.
 *
 * <p>Pure Java: no Android, no clock, no I/O, so the rule and its fallbacks are
 * covered by {@code tools/test-core.sh} without a device.
 */
public final class ResumeLocator {

    /**
     * How much agreed text a page match needs before it may move the start.
     *
     * <p>Same bar the automatic re-anchor uses for any correction
     * ({@link Reanchor#MIN_CONFIDENCE}). A match weaker than this is not worth
     * abandoning the saved percentage for; the percentage may be wrong, but a
     * weak text match can be wrong in a way that is harder to notice.
     */
    public static final double MIN_CONFIDENCE = Reanchor.MIN_CONFIDENCE;

    /** Where the start position came from. */
    public enum Source {
        /** The visible page text was found in the alignment. */
        PAGE,
        /** The saved reading percentage was used instead. */
        PERCENT
    }

    /** The chosen start position plus everything the UI needs to explain it. */
    public static final class Start {
        public final Source source;
        public final int unit;
        public final int lastUnit;
        /** Kindle page number used for the label, or 0 when unknown. */
        public final int page;
        /** Saved reading percentage, or 0 when there was no saved position. */
        public final int percent;
        /** Confidence of the page match; 0 for a percentage fallback with no match. */
        public final double confidence;
        /** Short, stable explanation for logcat. */
        public final String reason;

        Start(Source source, int unit, int lastUnit, int page, int percent,
              double confidence, String reason) {
            this.source = source;
            this.unit = unit;
            this.lastUnit = lastUnit;
            this.page = page;
            this.percent = percent;
            this.confidence = confidence;
            this.reason = reason;
        }

        /** True when the start came from the page text. */
        public boolean located() {
            return source == Source.PAGE && unit >= 0;
        }

        /** True when the position is a percentage estimate, not a located page. */
        public boolean approximate() {
            return !located();
        }

        /**
         * True when the screen has a saved position to resume from.
         *
         * <p>A page start still carries the saved percentage that made the
         * resume interesting; a session with no saved progress is just "Play",
         * exactly as before this feature.
         */
        public boolean resumable() {
            return percent > 0 && unit >= 0;
        }

        /**
         * The cue button text: the page when located, the percentage (marked
         * approximate) otherwise.
         */
        public String label() {
            if (located()) {
                return page > 0
                        ? "Continue from page " + page
                        : "Continue from the Kindle page";
            }
            if (resumable()) {
                return "Continue from " + percent + "% (approximate)";
            }
            return "Play";
        }

        /** The status line under the button, naming the same source as the label. */
        public String status() {
            if (located()) {
                String where = page > 0 ? "Kindle page " + page : "Kindle page located";
                return where + ". Press Continue to pick up there.";
            }
            if (resumable()) {
                return "Saved reading position: " + percent
                        + "% (approximate). Press Continue to pick up there.";
            }
            return "No saved reading position.";
        }
    }

    /** A whole-book page search and the start decision made from it. */
    public static final class Placement {
        /** Where the page sits in the alignment, or null when it could not be placed. */
        public final PageMatcher.Range pageMatch;
        public final Start start;

        Placement(PageMatcher.Range pageMatch, Start start) {
            this.pageMatch = pageMatch;
            this.start = start;
        }
    }

    private ResumeLocator() {
    }

    /**
     * Searches the whole alignment for the visible page and decides the start.
     *
     * <p>The search runs over the full unit range on purpose. Re-anchoring must
     * stay windowed so a repeated phrase cannot drag audio across the book, but
     * the first placement has no trustworthy position to be windowed around;
     * the saved percentage is precisely what is being corrected.
     *
     * @param matcher        alignment index, or null when there is none
     * @param pageText       visible text from the Kindle; empty when unavailable
     * @param kindleReady    the Kindle answered and is on the expected book
     * @param sameBook       the alignment title matches the open book
     * @param pageNumber     Kindle page number for the label, or 0
     * @param fallbackUnit   unit the percentage maps to, or {@link Resume#NO_UNIT}
     * @param fallbackPercent saved reading percentage, or 0 when there is none
     */
    public static Placement place(PageMatcher matcher, String pageText,
                                  boolean kindleReady, boolean sameBook,
                                  int pageNumber, int fallbackUnit, int fallbackPercent) {
        PageMatcher.Range match = null;
        if (matcher != null && pageText != null && !pageText.trim().isEmpty()) {
            // The page is also what drives page turns, so it is searched even
            // when the book title is uncertain. Only the *start* decision below
            // refuses an untrusted match.
            match = matcher.locateRange(pageText);
        }
        return new Placement(match, decide(match, kindleReady, sameBook, pageNumber,
                fallbackUnit, fallbackPercent));
    }

    /**
     * Decides the start from an already-computed page match.
     *
     * <p>Kept separate so the activity can reuse the one whole-book search it
     * already performs for page turning instead of scanning the alignment a
     * second time.
     */
    public static Start decide(PageMatcher.Range pageMatch, boolean kindleReady,
                               boolean sameBook, int pageNumber,
                               int fallbackUnit, int fallbackPercent) {
        if (fallbackPercent <= 0) {
            // No saved position means the old "Play from the beginning" path;
            // a page match must not silently turn it into a mid-book resume.
            return percent(fallbackUnit, 0, pageNumber, 0.0, "no saved progress");
        }
        if (pageMatch == null) {
            return percent(fallbackUnit, fallbackPercent, pageNumber, 0.0,
                    kindleReady ? "no page match" : "Kindle unavailable");
        }
        if (!kindleReady) {
            return percent(fallbackUnit, fallbackPercent, pageNumber, pageMatch.confidence,
                    "Kindle unavailable");
        }
        if (!sameBook) {
            return percent(fallbackUnit, fallbackPercent, pageNumber, pageMatch.confidence,
                    "different book");
        }
        if (pageMatch.confidence < MIN_CONFIDENCE) {
            return percent(fallbackUnit, fallbackPercent, pageNumber, pageMatch.confidence,
                    "below confidence " + MIN_CONFIDENCE);
        }
        return new Start(Source.PAGE, pageMatch.firstUnit, pageMatch.lastUnit, pageNumber,
                fallbackPercent, pageMatch.confidence, "visible page");
    }

    private static Start percent(int unit, int percent, int pageNumber, double confidence,
                                 String reason) {
        if (unit < 0) {
            unit = 0;
            percent = 0;
        }
        return new Start(Source.PERCENT, unit, unit, pageNumber, percent, confidence, reason);
    }
}
