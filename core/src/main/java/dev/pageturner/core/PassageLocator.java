package dev.pageturner.core;

/**
 * Places a passage the reader selected on the Kindle inside the audiobook.
 *
 * <p>This is the inverse of {@link ResumeLocator}: there the visible page chose
 * the start, here a deliberate selection does. The search is the same
 * whole-alignment one, and so is the confidence floor. The difference is
 * ambiguity: a page carries a screenful of words, while a selection may be two
 * words that occur a hundred times. The page the selection was made on is the
 * tie-break — it is the one position the reader was looking at — and the audio
 * position is the fallback anchor when the session does not know that page.
 *
 * <p>The plugin already expands a very short selection to its sentence before
 * pushing, because no amount of tie-breaking can place a single word reliably.
 * This class never guesses below {@link #MIN_CONFIDENCE}.
 *
 * <p>Pure Java: no Android, no clock, no I/O.
 */
public final class PassageLocator {

    /**
     * How much agreed text a match needs before it may move audio.
     *
     * <p>Same bar as the automatic re-anchor and the resume start. A weaker
     * match is not worth abandoning the current position for: a wrong jump is
     * more disruptive than a missed one, and the reader can simply tap again.
     */
    public static final double MIN_CONFIDENCE = Reanchor.MIN_CONFIDENCE;

    private PassageLocator() {
    }

    /**
     * The unit to prefer when the same words occur more than once.
     *
     * <p>The XPointers in the push identify the page the reader selected on. The
     * session already holds that page's unit range when the page number matches
     * the page it last placed, so that is the strongest anchor: the selection is
     * known to be on the page being heard. Otherwise only the audio position is
     * known, and it is still a better guess than the start of the book.
     *
     * @param selectionPage page the plugin reported for the selection
     * @param knownPage     page whose unit range the session holds, or 0
     * @param knownPageUnit first unit of {@code knownPage}, or negative
     * @param audioUnit     unit being spoken, or negative
     * @return the unit to anchor the search on, or a negative value for none
     */
    public static int anchor(int selectionPage, int knownPage, int knownPageUnit,
                             int audioUnit) {
        if (knownPageUnit >= 0 && selectionPage > 0 && selectionPage == knownPage) {
            return knownPageUnit;
        }
        return audioUnit;
    }

    /**
     * Finds the selected passage in the alignment.
     *
     * <p>Exact occurrences are ranked by distance from {@code anchorUnit}. When
     * there is no exact occurrence the approximate word-window fallback still
     * gets one chance, but only above {@link #MIN_CONFIDENCE}; otherwise the
     * caller must leave the audio where it is.
     *
     * @param matcher    alignment index, or null when there is none
     * @param text       the selected words, sentence-expanded by the plugin
     * @param anchorUnit preferred unit, or a negative value when unknown
     * @return the range to play, or null when nothing clears the floor
     */
    public static PageMatcher.Range locate(PageMatcher matcher, String text, int anchorUnit) {
        if (matcher == null || text == null || PageMatcher.compact(text).isEmpty()) {
            return null;
        }
        PageMatcher.Range exact = matcher.locateRangeNear(text, anchorUnit);
        PageMatcher.Range chosen = exact != null ? exact : matcher.locateRange(text);
        if (chosen == null || chosen.confidence < MIN_CONFIDENCE) {
            return null;
        }
        return chosen;
    }
}
