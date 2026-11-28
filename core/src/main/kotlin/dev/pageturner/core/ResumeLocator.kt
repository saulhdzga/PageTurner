package dev.pageturner.core

/**
 * Chooses the unit read-along should start at when the screen opens.
 *
 * The visible Kindle page wins whenever it can be trusted. Otherwise the saved
 * reading percentage remains a legitimate estimate and is labelled as such.
 * The automatic re-anchor window is deliberately untouched: this class only
 * decides where the session begins.
 */
class ResumeLocator private constructor() {

    /** Where the start position came from. */
    enum class Source {
        /** The visible page text was found in the alignment. */
        PAGE,

        /** The saved reading percentage was used instead. */
        PERCENT,
    }

    /** The chosen start position plus everything the UI needs to explain it. */
    class Start internal constructor(
        // @JvmField: the Java app and harnesses read these directly.
        @JvmField val source: Source?,
        @JvmField val unit: Int,
        @JvmField val lastUnit: Int,
        /** Kindle page number used for the label, or 0 when unknown. */
        @JvmField val page: Int,
        /** Saved reading percentage, or 0 when there was no saved position. */
        @JvmField val percent: Int,
        /** Confidence of the page match; 0 for a percentage fallback with no match. */
        @JvmField val confidence: Double,
        /** Short, stable explanation for logcat. */
        @JvmField val reason: String?,
    ) {
        /** True when the start came from the page text. */
        fun located(): Boolean {
            return source == Source.PAGE && unit >= 0
        }

        /** True when the position is a percentage estimate, not a located page. */
        fun approximate(): Boolean {
            return !located()
        }

        /** True when the screen has a saved position to resume from. */
        fun resumable(): Boolean {
            return percent > 0 && unit >= 0
        }

        /** The cue button text: the page when located, the percentage otherwise. */
        fun label(): String {
            if (located()) {
                return if (page > 0) {
                    "Continue from page $page"
                } else {
                    "Continue from the Kindle page"
                }
            }
            if (resumable()) {
                return "Continue from $percent% (approximate)"
            }
            return "Play"
        }

        /** The status line under the button, naming the same source as the label. */
        fun status(): String {
            if (located()) {
                val where = if (page > 0) "Kindle page $page" else "Kindle page located"
                return "$where. Press Continue to pick up there."
            }
            if (resumable()) {
                return "Saved reading position: $percent% (approximate). " +
                    "Press Continue to pick up there."
            }
            return "No saved reading position."
        }
    }

    /** A whole-book page search and the start decision made from it. */
    class Placement internal constructor(
        /** Where the page sits in the alignment, or null when it could not be placed. */
        @JvmField val pageMatch: PageMatcher.Range?,
        @JvmField val start: Start?,
    )

    companion object {

        /** How much agreed text a page match needs before it may move the start. */
        const val MIN_CONFIDENCE = Reanchor.MIN_CONFIDENCE

        /**
         * Searches the whole alignment for the visible page and decides the
         * start. The page search still runs when the book title is uncertain;
         * only the start decision refuses an untrusted match.
         */
        @JvmStatic
        fun place(
            matcher: PageMatcher?,
            pageText: String?,
            kindleReady: Boolean,
            sameBook: Boolean,
            pageNumber: Int,
            fallbackUnit: Int,
            fallbackPercent: Int,
        ): Placement {
            var match: PageMatcher.Range? = null
            if (matcher != null && pageText != null &&
                pageText.trim { it <= ' ' }.isNotEmpty()
            ) {
                match = matcher.locateRange(pageText)
            }
            return Placement(
                match,
                decide(match, kindleReady, sameBook, pageNumber, fallbackUnit, fallbackPercent),
            )
        }

        /** Decides the start from an already-computed page match. */
        @JvmStatic
        fun decide(
            pageMatch: PageMatcher.Range?,
            kindleReady: Boolean,
            sameBook: Boolean,
            pageNumber: Int,
            fallbackUnit: Int,
            fallbackPercent: Int,
        ): Start {
            if (fallbackPercent <= 0) {
                // A page match must not silently turn "Play" into a mid-book resume.
                return percent(fallbackUnit, 0, pageNumber, 0.0, "no saved progress")
            }
            if (pageMatch == null) {
                return percent(
                    fallbackUnit,
                    fallbackPercent,
                    pageNumber,
                    0.0,
                    if (kindleReady) "no page match" else "Kindle unavailable",
                )
            }
            if (!kindleReady) {
                return percent(
                    fallbackUnit,
                    fallbackPercent,
                    pageNumber,
                    pageMatch.confidence,
                    "Kindle unavailable",
                )
            }
            if (!sameBook) {
                return percent(
                    fallbackUnit,
                    fallbackPercent,
                    pageNumber,
                    pageMatch.confidence,
                    "different book",
                )
            }
            if (pageMatch.confidence < MIN_CONFIDENCE) {
                return percent(
                    fallbackUnit,
                    fallbackPercent,
                    pageNumber,
                    pageMatch.confidence,
                    "below confidence $MIN_CONFIDENCE",
                )
            }
            return Start(
                Source.PAGE,
                pageMatch.firstUnit,
                pageMatch.lastUnit,
                pageNumber,
                fallbackPercent,
                pageMatch.confidence,
                "visible page",
            )
        }

        private fun percent(
            unit: Int,
            percent: Int,
            pageNumber: Int,
            confidence: Double,
            reason: String,
        ): Start {
            var startUnit = unit
            var savedPercent = percent
            if (startUnit < 0) {
                startUnit = 0
                savedPercent = 0
            }
            return Start(
                Source.PERCENT,
                startUnit,
                startUnit,
                pageNumber,
                savedPercent,
                confidence,
                reason,
            )
        }
    }
}
