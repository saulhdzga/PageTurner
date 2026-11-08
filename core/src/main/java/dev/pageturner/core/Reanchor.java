package dev.pageturner.core;

/**
 * Decides whether a page read should move playback, and in which direction.
 *
 * <p>This is the policy half of automatic re-anchoring; the search half lives
 * in {@link PageMatcher#locateRange(String, int, int)}. Keeping the decision
 * here — pure, no Android, no clock — means the rule that guards against a
 * runaway seek can be tested exhaustively without a Kindle.
 *
 * <p>The failure this exists to prevent: a page whose text matches a repeated
 * phrase far from the reader, the app seeking there, reading a page, matching
 * the same phrase again, and seeking back. Audio that loops is worse than audio
 * that is a minute late, so every rule below prefers "do nothing" to a guess.
 *
 * <p>The asymmetry is deliberate. A forward seek skips words; a backward seek
 * replays them. Skipping is annoying, replaying in a loop is unusable, so a
 * backward move must be both close and a strong match, and the same backward
 * target cannot be chosen twice in a row.
 */
public final class Reanchor {

    /** Units searched on each side of the current page. */
    public static final int WINDOW_RADIUS = 10;

    /**
     * Furthest a backward correction may move, in units.
     *
     * <p>Roughly one page of narration. A page is a few dozen units at most,
     * so this allows a genuine one-page drift and refuses a jump that is more
     * likely to be another occurrence of the same words.
     */
    public static final int MAX_BACK_UNITS = 12;

    /** Below this confidence a match never moves audio. */
    public static final double MIN_CONFIDENCE = 0.70;

    /**
     * A backward seek needs more than the bare acceptance bar: replaying is the
     * expensive mistake, and the approximate matcher's floor is 0.65.
     */
    public static final double MIN_BACK_CONFIDENCE = 0.85;

    /** Do not seek back to the same unit again inside this window. */
    public static final long BACK_COOLDOWN_MS = 20_000L;

    /**
     * Automatic corrections stay muted for this long after a manual seek.
     *
     * <p>A seek moves the audio but not the page; for a few seconds the two
     * disagree for a good reason. The observed failure had the page loop
     * "correct" a selection jump six seconds after it started, so the window
     * has to cover a page turn's latency, not just the seek itself. Only the
     * first automatic correction is muted, so a real drift after that is still
     * repaired.
     */
    public static final long SEEK_SUPPRESS_MS = 8_000L;

    /**
     * Units searched on each side of a seek when locating the whole page.
     *
     * <p>{@link #WINDOW_RADIUS} sized around a page start could miss the whole
     * page when the selection sits near its bottom. A page is a few dozen units
     * at most, so this radius is comfortably wider than one page.
     */
    public static final int SEEK_PAGE_RADIUS = 40;

    public enum Action {
        /** The page already covers the audio, or the match is not trustworthy. */
        NONE,
        /** The page is ahead of the audio; skipping forward cannot loop. */
        SEEK_FORWARD,
        /** The page is behind, close, and strongly matched; replay a little. */
        SEEK_BACK
    }

    /** A decision plus the unit and confidence that produced it, for the log. */
    public static final class Decision {
        public final Action action;
        public final int targetUnit;
        public final int targetLastUnit;
        public final double confidence;
        /** Short, stable explanation; goes to logcat, never to the UI. */
        public final String reason;

        Decision(Action action, int targetUnit, int targetLastUnit,
                 double confidence, String reason) {
            this.action = action;
            this.targetUnit = targetUnit;
            this.targetLastUnit = targetLastUnit;
            this.confidence = confidence;
            this.reason = reason;
        }

        public boolean corrected() {
            return action != Action.NONE;
        }
    }

    private Reanchor() {
    }

    /**
     * How the unit a reader selected sits relative to the displayed page.
     *
     * <p>These are the four cases the app has to tell apart after a seek, and
     * they get different behaviour: a seek inside the page is simply consistent
     * (the page's range replaces the selection's), while a seek outside it is
     * authoritative and the page has to follow the audio. A page that cannot be
     * placed is treated as no evidence either way.
     */
    public enum SeekFit {
        /** No page range was available; the selection keeps its own range. */
        NO_PAGE,
        /** The page covers the seek; adopt the page's range so the loop is not fooled. */
        INSIDE_PAGE,
        /** The seek is before the page; the displayed page is ahead of the audio. */
        BEFORE_PAGE,
        /** The seek is after the page; the displayed page is behind the audio. */
        AFTER_PAGE
    }

    /**
     * The result of reconciling one manual seek with the page the Kindle shows.
     *
     * <p>{@link #firstUnit} and {@link #lastUnit} are the range the session
     * should hold afterwards. When the page covers the seek that is the page's
     * own range, which is the whole point: the selection is usually one
     * sentence, and treating it as the page made the turn loop advance after a
     * few seconds and skip the rest of the page.
     */
    public static final class SeekPlacement {
        public final SeekFit fit;
        public final int firstUnit;
        public final int lastUnit;
        /** Short, stable explanation; goes to logcat, never to the UI. */
        public final String reason;

        SeekPlacement(SeekFit fit, int firstUnit, int lastUnit, String reason) {
            this.fit = fit;
            this.firstUnit = firstUnit;
            this.lastUnit = lastUnit;
            this.reason = reason;
        }

        /** True when the page's range is the authority and replaces the seek's. */
        public boolean adoptPageRange() {
            return fit == SeekFit.INSIDE_PAGE;
        }

        /**
         * True when a deliberate seek has to win over the displayed page.
         *
         * <p>The caller must keep the audio where the seek put it and let the
         * page follow, instead of pulling the audio onto the page.
         */
        public boolean audioAuthoritative() {
            return fit != SeekFit.INSIDE_PAGE;
        }
    }

    /**
     * Reconciles a manual seek with the page read from the device.
     *
     * <p>A page that contains the sought unit is the normal case: its range is
     * adopted, so the page-turn loop knows the page is not finished when the
     * selected sentence ends. A page that does not contain it is the selection
     * spanning a page break, or a different edition: a deliberate seek must not
     * be undone, so the seek's range stays and the page follows the audio.
     *
     * <p>{@code unitCount} bounds the page-sized range given to the audio-wins
     * cases: the selection is only a sentence, and using it as the page made
     * the turn loop fire after that sentence. Extending it to one page's worth
     * restores the normal cadence without letting the page move the audio.
     *
     * @param soughtFirst first unit of the located selection
     * @param soughtLast  last unit of the located selection
     * @param pageRange   the displayed page's match, or null when it could not be placed
     * @param unitCount   total units in the audiobook, for clamping
     */
    public static SeekPlacement placeSeek(int soughtFirst, int soughtLast,
                                          PageMatcher.Range pageRange, int unitCount) {
        int soughtFrom = Math.min(soughtFirst, soughtLast);
        int soughtTo = Math.max(soughtFirst, soughtLast);
        if (pageRange == null) {
            return new SeekPlacement(SeekFit.NO_PAGE, soughtFrom, soughtTo,
                    "displayed page could not be placed");
        }
        if (overlaps(soughtFrom, soughtTo, pageRange.firstUnit, pageRange.lastUnit)) {
            return new SeekPlacement(SeekFit.INSIDE_PAGE,
                    pageRange.firstUnit, pageRange.lastUnit,
                    "seek inside page " + pageRange.firstUnit + "-" + pageRange.lastUnit);
        }
        int pageUnits = Math.max(1, pageRange.lastUnit - pageRange.firstUnit + 1);
        int pageSizedLast = soughtFrom + pageUnits - 1;
        if (unitCount > 0) {
            pageSizedLast = Math.min(pageSizedLast, unitCount - 1);
        }
        pageSizedLast = Math.max(soughtTo, pageSizedLast);
        if (soughtTo < pageRange.firstUnit) {
            return new SeekPlacement(SeekFit.BEFORE_PAGE, soughtFrom, pageSizedLast,
                    "seek " + soughtFrom + "-" + soughtTo + " before page "
                            + pageRange.firstUnit + "-" + pageRange.lastUnit);
        }
        return new SeekPlacement(SeekFit.AFTER_PAGE, soughtFrom, pageSizedLast,
                "seek " + soughtFrom + "-" + soughtTo + " after page "
                        + pageRange.firstUnit + "-" + pageRange.lastUnit);
    }

    /**
     * Whether an automatic correction must be skipped because of a manual seek.
     *
     * <p>Deliberately one-shot: the caller passes how many corrections this
     * seek already muted, so only the first automatic correction is refused.
     * The re-anchor path for genuine drift resumes immediately afterwards; a
     * seek must not disable it for the rest of the session.
     *
     * @param sinceSeekMs time since the seek, negative when there was none
     * @param muted       corrections already muted for that seek
     */
    public static boolean muteCorrection(long sinceSeekMs, int muted) {
        return muted <= 0 && sinceSeekMs >= 0 && sinceSeekMs < SEEK_SUPPRESS_MS;
    }

    /** First unit of the search window used to find the page around a seek. */
    public static int seekWindowFrom(int unit) {
        return Math.max(0, unit - SEEK_PAGE_RADIUS);
    }

    /** Last unit of the search window used to find the page around a seek. */
    public static int seekWindowTo(int unit, int unitCount) {
        if (unitCount <= 0) {
            return -1;
        }
        return Math.min(unitCount - 1, unit + SEEK_PAGE_RADIUS);
    }

    /** First unit of the window for a page starting at {@code currentFirstUnit}. */
    public static int windowFrom(int currentFirstUnit) {
        return Math.max(0, currentFirstUnit - WINDOW_RADIUS);
    }

    /** Last unit of the window for a page ending at {@code currentLastUnit}. */
    public static int windowTo(int currentLastUnit, int unitCount) {
        if (unitCount <= 0) {
            return -1;
        }
        return Math.min(unitCount - 1, currentLastUnit + WINDOW_RADIUS);
    }

    /**
     * Chooses what to do with a page match.
     *
     * @param currentFirstUnit first unit of the page the audio is on
     * @param currentLastUnit  last unit of the page the audio is on
     * @param match            the windowed match, or {@code null} when none
     * @param sinceBackSeekMs  time since the last backward correction, or
     *                         {@link Long#MAX_VALUE} if there has never been one
     * @param lastBackTarget   unit of that correction, or {@code -1}
     */
    public static Decision decide(int currentFirstUnit, int currentLastUnit,
                                  PageMatcher.Range match,
                                  long sinceBackSeekMs, int lastBackTarget) {
        if (match == null) {
            return none(0, 0, 0.0, "no match in the window");
        }
        if (match.confidence < MIN_CONFIDENCE) {
            return none(match.firstUnit, match.lastUnit, match.confidence,
                    "confidence below " + MIN_CONFIDENCE);
        }
        if (overlaps(currentFirstUnit, currentLastUnit, match.firstUnit, match.lastUnit)) {
            return none(match.firstUnit, match.lastUnit, match.confidence,
                    "page already covers the audio");
        }
        if (match.firstUnit > currentLastUnit) {
            // The page is ahead. Skipping forward cannot loop audio, so the
            // confidence bar is the only guard needed.
            return new Decision(Action.SEEK_FORWARD, match.firstUnit, match.lastUnit,
                    match.confidence, "page is ahead");
        }

        int back = currentFirstUnit - match.firstUnit;
        if (back > MAX_BACK_UNITS) {
            return none(match.firstUnit, match.lastUnit, match.confidence,
                    "backward " + back + " units exceeds cap " + MAX_BACK_UNITS);
        }
        if (match.confidence < MIN_BACK_CONFIDENCE) {
            return none(match.firstUnit, match.lastUnit, match.confidence,
                    "backward match below " + MIN_BACK_CONFIDENCE);
        }
        if (lastBackTarget >= 0 && match.firstUnit == lastBackTarget
                && sinceBackSeekMs >= 0 && sinceBackSeekMs < BACK_COOLDOWN_MS) {
            return none(match.firstUnit, match.lastUnit, match.confidence,
                    "already corrected to this unit " + sinceBackSeekMs + " ms ago");
        }
        return new Decision(Action.SEEK_BACK, match.firstUnit, match.lastUnit,
                match.confidence, "page is behind");
    }

    private static boolean overlaps(int firstA, int lastA, int firstB, int lastB) {
        return firstB <= lastA && lastB >= firstA;
    }

    private static Decision none(int unit, int lastUnit, double confidence, String reason) {
        return new Decision(Action.NONE, unit, lastUnit, confidence, reason);
    }
}
