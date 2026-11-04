package dev.pageturner.core

import java.util.Locale

/**
 * Locates the words rendered on a Kindle page inside the audiobook's sentence
 * list.
 *
 * Both sides go through [compact] first, which is the same normalisation the
 * generator's checker uses (`ops/audiobook/compare.py`): lowercase, unify curly
 * quotes and dashes, drop soft hyphens, and remove all whitespace. Whitespace is
 * removed rather than collapsed, so a different line-break or hyphenation
 * decision on the device cannot break the match.
 *
 * An exact prefix is preferred. When no prefix is found, a word-window fallback
 * can still place the page approximately: the first few words are compared
 * against the stream at coarse strides. That keeps a page from a slightly
 * different edition (or one with a heading the narrator skipped) usable instead
 * of stopping the session.
 *
 * Pure Kotlin: no Android imports, so the matching can be reasoned about and
 * tested without a device.
 */
class PageMatcher private constructor(
    private val stream: String,
    /** Compacted offset where each unit starts. */
    private val starts: IntArray,
    /** Compacted offset just past each unit. */
    private val ends: IntArray,
    /**
     * Compacted offset where each stream word starts, plus one sentinel at the
     * end. Words are contiguous after [compact], so word `i` spans
     * `[wordStarts[i], wordStarts[i + 1])`.
     */
    private val wordStarts: IntArray,
) {

    /**
     * Where a rendered page sits inside the sentence stream.
     *
     * [firstFraction] is how far into `firstUnit` the page begins. It exists
     * because a page break usually lands mid-sentence: the unit containing the
     * first character is already partly spoken, so a seek to that unit's start
     * would replay the part the listener already heard. Scaling the unit's
     * duration by this fraction lands close to the right word without needing
     * word-level timings.
     */
    class Range internal constructor(
        // @JvmField: app/ is Java and reads `range.firstUnit` / `.firstFraction`
        // as fields. Plain Kotlin vals would only expose getters and break it.
        @JvmField val firstUnit: Int,
        @JvmField val lastUnit: Int,
        /** Offset into `firstUnit` where the page starts, in `[0, 1)`. */
        @JvmField val firstFraction: Double,
        /**
         * True when the page was placed by the word-window fallback rather than
         * by an exact prefix. The UI can say "matched approximately" so the
         * listener knows a page may be off by a sentence or two.
         */
        @JvmField val approximate: Boolean,
        /**
         * How much text agreed with the match, in `[0, 1]`.
         *
         * An exact prefix is 1.0: the page's opening characters are literally
         * in the stream, which leaves no room for a wrong edition or a different
         * book. The approximate fallback reports the share of its eight-word
         * window that agreed, so a correction can require a stronger match than
         * the bare 0.65 acceptance bar before it moves audio.
         */
        @JvmField val confidence: Double,
    )

    fun unitCount(): Int {
        return starts.size
    }

    /**
     * Maps a compacted offset to the unit that contains it.
     *
     * Empty units carry no audio and share an offset with their successor, so
     * they are skipped forward.
     */
    fun unitAt(offset: Int): Int {
        if (starts.isEmpty()) {
            return -1
        }
        var low = 0
        var high = starts.size - 1
        var found = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= offset) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        while (found < starts.size - 1 && ends[found] == starts[found]) {
            found++
        }
        return found
    }

    /**
     * Finds the unit range covered by a rendered page.
     *
     * @return `{firstUnit, lastUnit}`, or `null` when neither an exact prefix
     *         nor an approximate word window can place the page
     */
    fun locate(pageText: String?): IntArray? {
        val range = locateRange(pageText) ?: return null
        return intArrayOf(range.firstUnit, range.lastUnit)
    }

    /**
     * Finds the unit range covered by a rendered page, including the position
     * of the page's first character inside its first unit.
     *
     * An exact prefix is tried first. If none appears, the page may still be
     * locatable approximately: [approximate] slides its first few words across
     * the stream and accepts a strong enough window. The result says which kind
     * of match it was.
     *
     * @return the range, or `null` when neither match succeeds
     */
    fun locateRange(pageText: String?): Range? {
        return locateRange(pageText, 0, starts.size - 1)
    }

    /**
     * Finds a page inside a slice of the unit stream.
     *
     * Re-anchoring searches only around the audio's current unit. The
     * alternative — the whole book — lets a repeated phrase (a running header,
     * a chapter epigraph, boilerplate) win over the place the reader actually
     * is, and a bad winner far away is exactly what makes the audio loop. The
     * window bounds both the forward and the backward blast radius of a wrong
     * match.
     *
     * The page's start is what must fall inside the window. A page that begins
     * in the last unit of the window may legitimately continue past it, so
     * [Range.lastUnit] can be larger than `toUnit`.
     *
     * @param fromUnit first unit searched, inclusive, clamped to the stream
     * @param toUnit   last unit searched, inclusive, clamped to the stream
     * @return the range, or `null` when nothing in the window matches
     */
    fun locateRange(pageText: String?, fromUnit: Int, toUnit: Int): Range? {
        val page = compact(pageText)
        if (page.isEmpty() || stream.isEmpty() || starts.isEmpty()) {
            return null
        }
        if (fromUnit > toUnit || toUnit < 0) {
            // An inverted or empty window is empty, not a one-unit search.
            return null
        }

        val from = maxOf(0, minOf(fromUnit, starts.size - 1))
        val to = maxOf(from, minOf(toUnit, starts.size - 1))
        val windowStart = starts[from]
        val windowEnd = ends[to]
        if (windowEnd <= windowStart) {
            // Every unit in the window is empty, so it cannot contain a page.
            return null
        }

        var at = -1
        for (size in PROBE_LENGTHS) {
            val length = minOf(size, page.length)
            if (length <= 0) {
                break
            }
            at = indexInWindow(page.substring(0, length), windowStart, windowEnd)
            if (at >= 0) {
                break
            }
        }
        if (at >= 0) {
            return rangeAt(at, page, false, 1.0)
        }
        return approximate(pageText, page, windowStart, windowEnd)
    }

    /**
     * Finds the exact occurrence closest to [anchorUnit].
     *
     * A selected phrase is often not unique: two people named the same, a
     * repeated line of dialogue, a chapter title quoted in the text. The page
     * the reader selected on is the only reliable disambiguator, so every exact
     * occurrence is scored by its distance from the anchor and the nearest one
     * wins. With no anchor (`anchorUnit < 0`) this is the first occurrence,
     * which is the plain whole-book search.
     *
     * Only exact prefixes are considered here. [locateRange] remains the
     * approximate fallback, and its confidence is what the caller checks; an
     * approximate match cannot be trusted to choose between occurrences.
     *
     * @param pageText   selected words, already as they appear on the device
     * @param anchorUnit unit the occurrence should be near, or a negative value
     * @return the nearest exact range, or `null` when none exists
     */
    fun locateRangeNear(pageText: String?, anchorUnit: Int): Range? {
        val page = compact(pageText)
        if (page.isEmpty() || stream.isEmpty() || starts.isEmpty()) {
            return null
        }
        for (size in PROBE_LENGTHS) {
            val length = minOf(size, page.length)
            if (length <= 0) {
                return null
            }
            val needle = page.substring(0, length)
            var at = stream.indexOf(needle)
            if (at < 0) {
                // The full selection may carry an edition difference the
                // shorter probes tolerate; try the next length like the plain
                // search does.
                continue
            }
            if (anchorUnit < 0) {
                return rangeAt(at, page, false, 1.0)
            }
            var bestAt = at
            var bestDistance = Long.MAX_VALUE
            var from = at
            while (from >= 0) {
                val unit = unitAt(from)
                if (unit >= 0) {
                    val distance = Math.abs(unit.toLong() - anchorUnit)
                    if (distance < bestDistance) {
                        bestDistance = distance
                        bestAt = from
                    }
                }
                from = stream.indexOf(needle, from + 1)
            }
            return rangeAt(bestAt, page, false, 1.0)
        }
        return null
    }

    /**
     * [String.indexOf] bounded to the compacted window.
     *
     * Unbounded `indexOf` would scan the rest of the book before admitting the
     * match is outside the window; a book is a few million characters and this
     * runs on every re-anchor.
     */
    private fun indexInWindow(needle: String, windowStart: Int, windowEnd: Int): Int {
        val last = minOf(windowEnd, stream.length) - needle.length
        for (i in maxOf(0, windowStart)..last) {
            if (stream.startsWith(needle, i)) {
                return i
            }
        }
        return -1
    }

    /**
     * Rough placement for a page whose exact prefix is missing.
     *
     * The page's leading words are compared, word for word, with windows of the
     * stream taken every [FALLBACK_STRIDE] words. Comparing words rather than
     * characters keeps this cheap and tolerant of the punctuation and
     * hyphenation differences that make an exact prefix fail; skipping the first
     * two and four page words lets a chapter heading or caption that the
     * narration omits fall outside the window.
     *
     * Only the best window above [FALLBACK_THRESHOLD] is accepted. A page from a
     * different edition still matches most content words, while a page from a
     * different book does not.
     *
     * The candidate starts are restricted to the same compacted window as the
     * exact search, so a repeated passage elsewhere in the book cannot win.
     */
    private fun approximate(
        pageText: String?,
        page: String,
        windowStart: Int,
        windowEnd: Int,
    ): Range? {
        val pageWords = compactedWords(pageText)
        val count = pageWords.size
        if (count < FALLBACK_MIN_WORDS) {
            return null
        }

        val firstWord = firstWordAtOrAfter(windowStart)
        // A word that starts exactly at windowEnd belongs to the next unit,
        // which is outside the window.
        val lastWord = firstWordAtOrAfter(windowEnd) - 1
        var bestScore = 0.0
        var best: Range? = null

        for (skip in FALLBACK_SKIPS) {
            val window = minOf(FALLBACK_WORDS, count - skip)
            if (window < FALLBACK_MIN_WORDS) {
                break
            }
            var start = firstWord
            while (start + window - 1 <= lastWord) {
                val score = windowScore(pageWords, skip, start, window)
                if (score <= bestScore) {
                    start += FALLBACK_STRIDE
                    continue
                }
                bestScore = score
                // The window is where the audible part of the page begins.
                // Leading words were skipped precisely because they may not be
                // narrated (a heading or caption), so the page start is the
                // window start rather than a guess before it.
                var at = wordStarts[start]
                if (at >= stream.length) {
                    at = stream.length - 1
                }
                best = rangeAt(at, page, true, score)
                start += FALLBACK_STRIDE
            }
        }

        // All skips are compared: a heading shifts the page by a word or two,
        // and a window that starts on the heading can still clear the bar with
        // the following words while pointing at the wrong unit. The skip that
        // aligns the page exactly scores higher and wins.
        return if (bestScore >= FALLBACK_THRESHOLD) best else null
    }

    /** Index of the first stream word starting at or after [offset]. */
    private fun firstWordAtOrAfter(offset: Int): Int {
        val streamWords = wordStarts.size - 1
        var low = 0
        var high = streamWords
        while (low < high) {
            val mid = (low + high) ushr 1
            if (wordStarts[mid] < offset) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    /** Share of [window] page words that agree with the stream window. */
    private fun windowScore(
        pageWords: List<String>,
        pageWord: Int,
        streamWord: Int,
        window: Int,
    ): Double {
        var total = 0.0
        for (i in 0 until window) {
            val at = streamWord + i
            val end = wordStarts[at + 1]
            total += wordScore(wordStarts[at], end, pageWords[pageWord + i])
        }
        return total / window
    }

    /**
     * Similarity of one page word to one stream word, in `[0, 1]`.
     *
     * Punctuation is ignored (a compacted word keeps its commas); a shared
     * prefix of [PARTIAL_PREFIX] characters earns half credit, which is enough
     * for hyphenation or an inflected form without letting unrelated words
     * through. No allocation: this runs on every candidate window.
     */
    private fun wordScore(from: Int, to: Int, pageWord: String): Double {
        if (sameWord(from, to, pageWord)) {
            return 1.0
        }
        var streamAt = from
        var pageAt = 0
        var common = 0
        while (streamAt < to && pageAt < pageWord.length) {
            val a = stream[streamAt]
            val b = pageWord[pageAt]
            if (!isWordChar(a)) {
                streamAt++
                continue
            }
            if (!isWordChar(b)) {
                pageAt++
                continue
            }
            if (a != b) {
                break
            }
            common++
            streamAt++
            pageAt++
        }
        return if (common >= PARTIAL_PREFIX) 0.5 else 0.0
    }

    /** Equality of a stream word span and a page word, ignoring punctuation. */
    private fun sameWord(from: Int, to: Int, pageWord: String): Boolean {
        var streamAt = from
        var pageAt = 0
        while (true) {
            while (streamAt < to && !isWordChar(stream[streamAt])) {
                streamAt++
            }
            while (pageAt < pageWord.length && !isWordChar(pageWord[pageAt])) {
                pageAt++
            }
            if (streamAt >= to || pageAt >= pageWord.length) {
                return streamAt >= to && pageAt >= pageWord.length
            }
            if (stream[streamAt] != pageWord[pageAt]) {
                return false
            }
            streamAt++
            pageAt++
        }
    }

    /** Builds a range from a compacted stream offset. */
    private fun rangeAt(
        at: Int,
        page: String,
        approximate: Boolean,
        confidence: Double,
    ): Range? {
        val first = unitAt(at)
        if (first < 0) {
            return null
        }

        // The last unit that ends inside the page. A unit straddling the page
        // boundary is not contained, and the one starting after the page is not
        // either.
        val pageEnd = at + page.length
        var last = first
        var i = first
        while (i < starts.size && starts[i] < pageEnd) {
            if (ends[i] > starts[i] && ends[i] <= pageEnd) {
                last = i
            }
            i++
        }

        // Empty units carry no audio and are skipped by unitAt, so a unit with
        // zero length can only be reported as the fraction origin: 0.
        val span = ends[first] - starts[first]
        var fraction = if (span <= 0) 0.0 else (at - starts[first]).toDouble() / span.toDouble()
        if (fraction < 0.0) {
            fraction = 0.0
        } else if (fraction >= 1.0) {
            // A page cannot start past the end of the unit that contains it.
            fraction = 0.999999
        }
        return Range(first, last, fraction, approximate, confidence)
    }

    companion object {

        /** Prefix lengths tried, longest first, before the fallback runs. */
        private val PROBE_LENGTHS = intArrayOf(150, 120, 80, 60, 40)

        /** Words of the page used by the approximate fallback. */
        private const val FALLBACK_WORDS = 8

        /** Fewer words than this cannot identify a page. */
        private const val FALLBACK_MIN_WORDS = 5

        /**
         * Stream words skipped between fallback candidates. One word is already
         * a coarse step (several characters) and, unlike a larger stride, cannot
         * miss the only window that aligns with the page.
         */
        private const val FALLBACK_STRIDE = 1

        /** Leading words that may be skipped: chapter headings, image captions. */
        private val FALLBACK_SKIPS = intArrayOf(0, 2, 4)

        /** Share of the word window that must agree to accept a fallback match. */
        private const val FALLBACK_THRESHOLD = 0.65

        /** A shared prefix this long is a partial word match, not a miss. */
        private const val PARTIAL_PREFIX = 4

        private const val SOFT_HYPHEN = '\u00ad'

        /**
         * Builds the compacted stream of all units, with the offset-to-unit map.
         */
        @JvmStatic
        fun of(unitTexts: List<String?>?): PageMatcher {
            val texts = unitTexts ?: emptyList()
            val builder = StringBuilder()
            val starts = IntArray(texts.size)
            val ends = IntArray(texts.size)
            val words = WordStarts()
            for (i in texts.indices) {
                starts[i] = builder.length
                appendCompacted(texts[i], builder, words)
                ends[i] = builder.length
            }
            val wordStarts = words.toArray(builder.length)
            return PageMatcher(builder.toString(), starts, ends, wordStarts)
        }

        /** Growable list of compacted word offsets. */
        private class WordStarts {
            private var data = IntArray(64)
            private var size = 0

            fun add(offset: Int) {
                if (size == data.size) {
                    data = data.copyOf(data.size * 2)
                }
                data[size++] = offset
            }

            fun toArray(end: Int): IntArray {
                val out = data.copyOf(size + 1)
                out[size] = end
                return out
            }
        }

        /**
         * Appends one unit and records where each of its words starts.
         *
         * Splitting on whitespace before [compact] yields the same compacted
         * stream — that method removes whitespace character by character — while
         * preserving word boundaries the fallback needs.
         */
        private fun appendCompacted(text: String?, out: StringBuilder, words: WordStarts) {
            if (text == null) {
                return
            }
            var from = 0
            for (i in 0..text.length) {
                val boundary = i == text.length ||
                    Character.isWhitespace(text[i]) ||
                    Character.isSpaceChar(text[i])
                if (!boundary) {
                    continue
                }
                if (i > from) {
                    val word = compact(text.substring(from, i))
                    if (word.isNotEmpty()) {
                        words.add(out.length)
                        out.append(word)
                    }
                }
                from = i + 1
            }
        }

        private fun isWordChar(c: Char): Boolean {
            return Character.isLetterOrDigit(c)
        }

        /** The page's words, each already compacted. */
        private fun compactedWords(text: String?): List<String> {
            val words = ArrayList<String>()
            if (text == null) {
                return words
            }
            var from = 0
            for (i in 0..text.length) {
                val boundary = i == text.length ||
                    Character.isWhitespace(text[i]) ||
                    Character.isSpaceChar(text[i])
                if (!boundary) {
                    continue
                }
                if (i > from) {
                    val word = compact(text.substring(from, i))
                    if (word.isNotEmpty()) {
                        words.add(word)
                    }
                }
                from = i + 1
            }
            return words
        }

        /**
         * The generator's compact form: no whitespace, no soft hyphens,
         * lowercase, and typographic punctuation reduced to ASCII.
         */
        @JvmStatic
        fun compact(text: String?): String {
            if (text == null) {
                return ""
            }
            val mapped = StringBuilder(text.length)
            for (c in text) {
                when (c) {
                    SOFT_HYPHEN -> {
                        // dropped: the renderer may insert it at a line break
                    }
                    '\u2018', '\u2019' -> mapped.append('\'')
                    '\u201c', '\u201d' -> mapped.append('"')
                    '\u2013', '\u2014' -> mapped.append('-')
                    '\u2026' -> mapped.append("...")
                    '\u00a0' -> mapped.append(' ')
                    else -> mapped.append(c)
                }
            }

            // Locale.ROOT matters: a Turkish default locale would map 'I' to a
            // dotless 'ı' and break every match.
            val lowered = mapped.toString().lowercase(Locale.ROOT)
            val out = StringBuilder(lowered.length)
            for (c in lowered) {
                if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                    continue
                }
                out.append(c)
            }
            return out.toString()
        }

        /**
         * The audiobook directory name for a Kindle book path.
         *
         * Basename without `.epub`, lowercased, every run of characters outside
         * `[a-z0-9]` replaced by one `-`, ends trimmed. Non-ASCII letters
         * deliberately count as non-alphanumeric:
         * `Daniel Suárez - Daemon.epub` becomes `daniel-su-rez-daemon`.
         */
        @JvmStatic
        fun slugFor(bookPath: String?): String {
            if (bookPath == null) {
                return ""
            }
            var name = bookPath
            val slash = maxOf(name.lastIndexOf('/'), name.lastIndexOf('\\'))
            if (slash >= 0) {
                name = name.substring(slash + 1)
            }
            if (name.lowercase(Locale.ROOT).endsWith(".epub")) {
                name = name.substring(0, name.length - ".epub".length)
            }
            val slug = name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-")
            var start = 0
            var end = slug.length
            while (start < end && slug[start] == '-') {
                start++
            }
            while (end > start && slug[end - 1] == '-') {
                end--
            }
            return slug.substring(start, end)
        }
    }
}
