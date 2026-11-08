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
