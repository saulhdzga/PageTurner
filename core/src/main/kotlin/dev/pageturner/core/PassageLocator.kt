package dev.pageturner.core

/**
 * Places a passage the reader selected on the Kindle inside the audiobook.
 *
 * This is the inverse of [ResumeLocator]: there the visible page chose the
 * start, here a deliberate selection does. The page the selection was made on
 * is the tie-break, and the audio position is the fallback anchor when the
 * session does not know that page.
 */
class PassageLocator private constructor() {

    companion object {

        /** How much agreed text a match needs before it may move audio. */
        const val MIN_CONFIDENCE = Reanchor.MIN_CONFIDENCE

        /**
         * The unit to prefer when the same words occur more than once.
         *
         * Returns the known page's first unit when the selection was made on
         * that page; otherwise returns the current audio unit.
         */
        @JvmStatic
        fun anchor(
            selectionPage: Int,
            knownPage: Int,
            knownPageUnit: Int,
            audioUnit: Int,
        ): Int {
            if (knownPageUnit >= 0 && selectionPage > 0 && selectionPage == knownPage) {
                return knownPageUnit
            }
            return audioUnit
        }

        /**
         * Finds the selected passage in the alignment.
         *
         * Exact occurrences are ranked by distance from [anchorUnit]. When
         * there is no exact occurrence the approximate word-window fallback
         * still gets one chance, but only above [MIN_CONFIDENCE].
         */
        @JvmStatic
        fun locate(matcher: PageMatcher?, text: String?, anchorUnit: Int): PageMatcher.Range? {
            if (matcher == null || text == null || PageMatcher.compact(text).isEmpty()) {
                return null
            }
            val exact = matcher.locateRangeNear(text, anchorUnit)
            val chosen = exact ?: matcher.locateRange(text)
            return if (chosen == null || chosen.confidence < MIN_CONFIDENCE) null else chosen
        }
    }
}
