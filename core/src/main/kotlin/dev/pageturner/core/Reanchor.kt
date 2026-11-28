package dev.pageturner.core

/**
 * Decides whether a page read should move playback, and in which direction.
 *
 * The policy half of automatic re-anchoring is kept separate from the search
 * in [PageMatcher]. Every rule prefers doing nothing to a guess: audio that
 * loops is worse than audio that is a little late.
 */
class Reanchor private constructor() {

    enum class Action {
        /** The page already covers the audio, or the match is not trustworthy. */
        NONE,

        /** The page is ahead of the audio; skipping forward cannot loop. */
        SEEK_FORWARD,

        /** The page is behind, close, and strongly matched; replay a little. */
        SEEK_BACK,
    }

    /** A decision plus the unit and confidence that produced it, for the log. */
    class Decision internal constructor(
        // @JvmField: the Java app and harnesses read these directly.
        @JvmField val action: Action?,
        @JvmField val targetUnit: Int,
        @JvmField val targetLastUnit: Int,
        @JvmField val confidence: Double,
        /** Short, stable explanation; goes to logcat, never to the UI. */
        @JvmField val reason: String?,
    ) {
        fun corrected(): Boolean {
            return action != Action.NONE
        }
    }

    /** How a deliberate seek sits relative to the displayed page. */
    enum class SeekFit {
        /** No page range was available; the selection keeps its own range. */
        NO_PAGE,

        /** The page covers the seek; adopt the page's range. */
        INSIDE_PAGE,

        /** The seek is before the page; the displayed page is ahead of the audio. */
        BEFORE_PAGE,

        /** The seek is after the page; the displayed page is behind the audio. */
        AFTER_PAGE,
    }

    /** The result of reconciling one manual seek with the displayed page. */
    class SeekPlacement internal constructor(
        @JvmField val fit: SeekFit?,
        @JvmField val firstUnit: Int,
        @JvmField val lastUnit: Int,
        /** Short, stable explanation; goes to logcat, never to the UI. */
        @JvmField val reason: String?,
    ) {
        /** True when the page's range replaces the seek's. */
        fun adoptPageRange(): Boolean {
            return fit == SeekFit.INSIDE_PAGE
        }

        /** True when a deliberate seek has to win over the displayed page. */
        fun audioAuthoritative(): Boolean {
            return fit != SeekFit.INSIDE_PAGE
        }
    }

    companion object {

        /** Units searched on each side of the current page. */
        const val WINDOW_RADIUS = 10

        /** Furthest a backward correction may move, in units. */
        const val MAX_BACK_UNITS = 12

        /** Below this confidence a match never moves audio. */
        const val MIN_CONFIDENCE = 0.70

        /** A backward seek needs more than the bare acceptance bar. */
        const val MIN_BACK_CONFIDENCE = 0.85

        /** Do not seek back to the same unit again inside this window. */
        const val BACK_COOLDOWN_MS = 20_000L

        /** Automatic corrections stay muted for this long after a manual seek. */
        const val SEEK_SUPPRESS_MS = 8_000L

        /** Units searched on each side of a seek when locating the whole page. */
        const val SEEK_PAGE_RADIUS = 40

        /**
         * Reconciles a manual seek with the page read from the device.
         *
         * A page that contains the sought unit supplies the range afterwards.
         * Otherwise the seek stays authoritative and is extended to roughly a
         * page so the page-turn loop keeps its normal cadence.
         */
        @JvmStatic
        fun placeSeek(
            soughtFirst: Int,
            soughtLast: Int,
            pageRange: PageMatcher.Range?,
            unitCount: Int,
        ): SeekPlacement {
            val soughtFrom = minOf(soughtFirst, soughtLast)
            val soughtTo = maxOf(soughtFirst, soughtLast)
            if (pageRange == null) {
                return SeekPlacement(
                    SeekFit.NO_PAGE,
                    soughtFrom,
                    soughtTo,
                    "displayed page could not be placed",
                )
            }
            if (overlaps(soughtFrom, soughtTo, pageRange.firstUnit, pageRange.lastUnit)) {
                return SeekPlacement(
                    SeekFit.INSIDE_PAGE,
                    pageRange.firstUnit,
                    pageRange.lastUnit,
                    "seek inside page ${pageRange.firstUnit}-${pageRange.lastUnit}",
                )
            }
            // Keep Java's Int wrapping semantics for all arithmetic here.
            val pageUnits = maxOf(1, pageRange.lastUnit - pageRange.firstUnit + 1)
            var pageSizedLast = soughtFrom + pageUnits - 1
            if (unitCount > 0) {
                pageSizedLast = minOf(pageSizedLast, unitCount - 1)
            }
            pageSizedLast = maxOf(soughtTo, pageSizedLast)
            if (soughtTo < pageRange.firstUnit) {
                return SeekPlacement(
                    SeekFit.BEFORE_PAGE,
                    soughtFrom,
                    pageSizedLast,
                    "seek $soughtFrom-$soughtTo before page " +
                        "${pageRange.firstUnit}-${pageRange.lastUnit}",
                )
            }
            return SeekPlacement(
                SeekFit.AFTER_PAGE,
                soughtFrom,
                pageSizedLast,
                "seek $soughtFrom-$soughtTo after page " +
                    "${pageRange.firstUnit}-${pageRange.lastUnit}",
            )
        }

        /**
         * Whether an automatic correction must be skipped because of a manual
         * seek. Deliberately one-shot: only the first correction is muted.
         */
        @JvmStatic
        fun muteCorrection(sinceSeekMs: Long, muted: Int): Boolean {
            return muted <= 0 && sinceSeekMs >= 0 && sinceSeekMs < SEEK_SUPPRESS_MS
        }

        /** First unit of the search window used to find the page around a seek. */
        @JvmStatic
        fun seekWindowFrom(unit: Int): Int {
            return maxOf(0, unit - SEEK_PAGE_RADIUS)
        }

        /** Last unit of the search window used to find the page around a seek. */
        @JvmStatic
        fun seekWindowTo(unit: Int, unitCount: Int): Int {
            if (unitCount <= 0) {
                return -1
            }
            return minOf(unitCount - 1, unit + SEEK_PAGE_RADIUS)
        }

        /** First unit of the window for a page starting at [currentFirstUnit]. */
        @JvmStatic
        fun windowFrom(currentFirstUnit: Int): Int {
            return maxOf(0, currentFirstUnit - WINDOW_RADIUS)
        }

        /** Last unit of the window for a page ending at [currentLastUnit]. */
        @JvmStatic
        fun windowTo(currentLastUnit: Int, unitCount: Int): Int {
            if (unitCount <= 0) {
                return -1
            }
            return minOf(unitCount - 1, currentLastUnit + WINDOW_RADIUS)
        }

        /** Chooses what to do with a page match. */
        @JvmStatic
        fun decide(
            currentFirstUnit: Int,
            currentLastUnit: Int,
            match: PageMatcher.Range?,
            sinceBackSeekMs: Long,
            lastBackTarget: Int,
        ): Decision {
            if (match == null) {
                return none(0, 0, 0.0, "no match in the window")
            }
            if (match.confidence < MIN_CONFIDENCE) {
                return none(
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "confidence below $MIN_CONFIDENCE",
                )
            }
            if (overlaps(currentFirstUnit, currentLastUnit, match.firstUnit, match.lastUnit)) {
                return none(
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "page already covers the audio",
                )
            }
            if (match.firstUnit > currentLastUnit) {
                // Skipping forward cannot loop audio, so the confidence bar is
                // the only guard needed.
                return Decision(
                    Action.SEEK_FORWARD,
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "page is ahead",
                )
            }

            val back = currentFirstUnit - match.firstUnit
            if (back > MAX_BACK_UNITS) {
                return none(
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "backward $back units exceeds cap $MAX_BACK_UNITS",
                )
            }
            if (match.confidence < MIN_BACK_CONFIDENCE) {
                return none(
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "backward match below $MIN_BACK_CONFIDENCE",
                )
            }
            if (lastBackTarget >= 0 && match.firstUnit == lastBackTarget &&
                sinceBackSeekMs >= 0 && sinceBackSeekMs < BACK_COOLDOWN_MS
            ) {
                return none(
                    match.firstUnit,
                    match.lastUnit,
                    match.confidence,
                    "already corrected to this unit $sinceBackSeekMs ms ago",
                )
            }
            return Decision(
                Action.SEEK_BACK,
                match.firstUnit,
                match.lastUnit,
                match.confidence,
                "page is behind",
            )
        }

        private fun overlaps(firstA: Int, lastA: Int, firstB: Int, lastB: Int): Boolean {
            return firstB <= lastA && lastB >= firstA
        }

        private fun none(
            unit: Int,
            lastUnit: Int,
            confidence: Double,
            reason: String,
        ): Decision {
            return Decision(Action.NONE, unit, lastUnit, confidence, reason)
        }
    }
}
