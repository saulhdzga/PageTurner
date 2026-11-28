package dev.pageturner.core

/**
 * Maps a saved reading percentage onto the sentence where playback should
 * start.
 *
 * The estimate is snapped back to the first sentence of the paragraph that
 * contains it. A time outside the audio is clamped to a real unit, and a book
 * marked finished starts over rather than resuming at the last sentence.
 */
class Resume private constructor() {

    companion object {

        /** Returned when there is no unit to start at. */
        const val NO_UNIT = -1

        /**
         * First unit to start at for a saved reading position.
         *
         * Returns [NO_UNIT] when there are no units. Null timing arrays are
         * treated as an empty alignment; null or short paragraph keys leave the
         * closest sentence unsnapped.
         */
        @JvmStatic
        fun startUnit(
            percent: Int,
            finished: Boolean,
            unitStartsMs: LongArray?,
            unitEndsMs: LongArray?,
            paragraphKeys: LongArray?,
        ): Int {
            val starts = unitStartsMs ?: return NO_UNIT
            val ends = unitEndsMs ?: return NO_UNIT
            val count = minOf(starts.size, ends.size)
            if (count == 0) {
                return NO_UNIT
            }
            if (finished || percent <= 0) {
                return 0
            }

            val pct = minOf(100, percent)
            val totalMs = ends[count - 1]
            if (totalMs <= 0) {
                return 0
            }

            // Split the multiplication so a long audiobook cannot overflow.
            val targetMs = (totalMs / 100) * pct + (totalMs % 100) * pct / 100

            // Last unit whose start is not past the target. Past the end this
            // stays on the last unit.
            var at = 0
            for (i in 1 until count) {
                if (starts[i] > targetMs) {
                    break
                }
                at = i
            }
            return firstOfParagraph(at, paragraphKeys, count)
        }

        /** Walks back to the first unit of the paragraph holding [unit]. */
        private fun firstOfParagraph(unit: Int, keys: LongArray?, count: Int): Int {
            if (keys == null || keys.size < count) {
                return unit
            }
            var first = unit
            while (first > 0 && keys[first - 1] == keys[first]) {
                first--
            }
            return first
        }
    }
}
