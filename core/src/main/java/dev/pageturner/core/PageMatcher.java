package dev.pageturner.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Locates the words rendered on a Kindle page inside the audiobook's sentence
 * list.
 *
 * <p>Both sides go through {@link #compact(String)} first, which is the same
 * normalisation the generator's checker uses ({@code ops/audiobook/compare.py}):
 * lowercase, unify curly quotes and dashes, drop soft hyphens, and remove all
 * whitespace. Whitespace is removed rather than collapsed, so a different
 * line-break or hyphenation decision on the device cannot break the match.
 *
 * <p>An exact prefix is preferred. When no prefix is found, a word-window
 * fallback can still place the page approximately: the first few words are
 * compared against the stream at coarse strides. That keeps a page from a
 * slightly different edition (or one with a heading the narrator skipped)
 * usable instead of stopping the session.
 *
 * <p>Pure Java: no Android imports, so the matching can be reasoned about and
 * tested without a device.
 */
public final class PageMatcher {

    /** Prefix lengths tried, longest first, before the fallback runs. */
    private static final int[] PROBE_LENGTHS = {150, 120, 80, 60, 40};

    /** Words of the page used by the approximate fallback. */
    private static final int FALLBACK_WORDS = 8;
    /** Fewer words than this cannot identify a page. */
    private static final int FALLBACK_MIN_WORDS = 5;
    /**
     * Stream words skipped between fallback candidates. One word is already a
     * coarse step (several characters) and, unlike a larger stride, cannot
     * miss the only window that aligns with the page.
     */
    private static final int FALLBACK_STRIDE = 1;
    /** Leading words that may be skipped: chapter headings, image captions. */
    private static final int[] FALLBACK_SKIPS = {0, 2, 4};
    /** Share of the word window that must agree to accept a fallback match. */
    private static final double FALLBACK_THRESHOLD = 0.65;
    /** A shared prefix this long is a partial word match, not a miss. */
    private static final int PARTIAL_PREFIX = 4;

    private static final char SOFT_HYPHEN = '\u00ad';

    private final String stream;
    /** Compacted offset where each unit starts. */
    private final int[] starts;
    /** Compacted offset just past each unit. */
    private final int[] ends;
    /**
     * Compacted offset where each stream word starts, plus one sentinel at the
     * end. Words are contiguous after {@link #compact(String)}, so word
     * {@code i} spans {@code [wordStarts[i], wordStarts[i + 1])}.
     */
    private final int[] wordStarts;

    private PageMatcher(String stream, int[] starts, int[] ends, int[] wordStarts) {
        this.stream = stream;
        this.starts = starts;
        this.ends = ends;
        this.wordStarts = wordStarts;
    }

    /**
     * Builds the compacted stream of all units, with the offset-to-unit map.
     */
    public static PageMatcher of(List<String> unitTexts) {
        List<String> texts = unitTexts == null ? new ArrayList<>() : unitTexts;
        StringBuilder builder = new StringBuilder();
        int[] starts = new int[texts.size()];
        int[] ends = new int[texts.size()];
        WordStarts words = new WordStarts();
        for (int i = 0; i < texts.size(); i++) {
            starts[i] = builder.length();
            appendCompacted(texts.get(i), builder, words);
            ends[i] = builder.length();
        }
        int[] wordStarts = words.toArray(builder.length());
        return new PageMatcher(builder.toString(), starts, ends, wordStarts);
    }

    /** Growable list of compacted word offsets. */
    private static final class WordStarts {
        private int[] data = new int[64];
        private int size;

        void add(int offset) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = offset;
        }

        int[] toArray(int end) {
            int[] out = Arrays.copyOf(data, size + 1);
            out[size] = end;
            return out;
        }
    }

    /**
     * Appends one unit and records where each of its words starts.
     *
     * <p>Splitting on whitespace before {@link #compact(String)} yields the same
     * compacted stream — that method removes whitespace character by character —
     * while preserving word boundaries the fallback needs.
     */
    private static void appendCompacted(String text, StringBuilder out, WordStarts words) {
        if (text == null) {
            return;
        }
        int from = 0;
        for (int i = 0; i <= text.length(); i++) {
            boolean boundary = i == text.length()
                    || Character.isWhitespace(text.charAt(i))
                    || Character.isSpaceChar(text.charAt(i));
            if (!boundary) {
                continue;
            }
            if (i > from) {
                String word = compact(text.substring(from, i));
                if (!word.isEmpty()) {
                    words.add(out.length());
                    out.append(word);
                }
            }
            from = i + 1;
        }
    }

    public int unitCount() {
        return starts.length;
    }

    /**
     * Maps a compacted offset to the unit that contains it.
     *
     * <p>Empty units carry no audio and share an offset with their successor,
     * so they are skipped forward.
     */
    public int unitAt(int offset) {
        if (starts.length == 0) {
            return -1;
        }
        int low = 0;
        int high = starts.length - 1;
        int found = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (starts[mid] <= offset) {
                found = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        while (found < starts.length - 1 && ends[found] == starts[found]) {
            found++;
        }
        return found;
    }

    /**
     * Where a rendered page sits inside the sentence stream.
     *
     * <p>{@link #firstFraction} is how far into {@code firstUnit} the page
     * begins. It exists because a page break usually lands mid-sentence: the
     * unit containing the first character is already partly spoken, so a seek
     * to that unit's start would replay the part the listener already heard.
     * Scaling the unit's duration by this fraction lands close to the right
     * word without needing word-level timings.
     */
    public static final class Range {
        public final int firstUnit;
        public final int lastUnit;
        /** Offset into {@code firstUnit} where the page starts, in {@code [0, 1)}. */
        public final double firstFraction;
        /**
         * True when the page was placed by the word-window fallback rather than
         * by an exact prefix. The UI can say "matched approximately" so the
         * listener knows a page may be off by a sentence or two.
         */
        public final boolean approximate;
        /**
         * How much text agreed with the match, in {@code [0, 1]}.
         *
         * <p>An exact prefix is 1.0: the page's opening characters are literally
         * in the stream, which leaves no room for a wrong edition or a different
         * book. The approximate fallback reports the share of its eight-word
         * window that agreed, so a correction can require a stronger match than
         * the bare 0.65 acceptance bar before it moves audio.
         */
        public final double confidence;

        Range(int firstUnit, int lastUnit, double firstFraction, boolean approximate,
              double confidence) {
            this.firstUnit = firstUnit;
            this.lastUnit = lastUnit;
            this.firstFraction = firstFraction;
            this.approximate = approximate;
            this.confidence = confidence;
        }
    }

    /**
     * Finds the unit range covered by a rendered page.
     *
     * @return {@code {firstUnit, lastUnit}}, or {@code null} when neither an
     *         exact prefix nor an approximate word window can place the page
     */
    public int[] locate(String pageText) {
        Range range = locateRange(pageText);
        return range == null ? null : new int[]{range.firstUnit, range.lastUnit};
    }

    /**
     * Finds the unit range covered by a rendered page, including the position
     * of the page's first character inside its first unit.
     *
     * <p>An exact prefix is tried first. If none appears, the page may still be
     * locatable approximately: {@link #approximate(String)} slides its first
     * few words across the stream and accepts a strong enough window. The
     * result says which kind of match it was.
     *
     * @return the range, or {@code null} when neither match succeeds
     */
    public Range locateRange(String pageText) {
        return locateRange(pageText, 0, starts.length - 1);
    }

    /**
     * Finds a page inside a slice of the unit stream.
     *
     * <p>Re-anchoring searches only around the audio's current unit. The
     * alternative — the whole book — lets a repeated phrase (a running header,
     * a chapter epigraph, boilerplate) win over the place the reader actually
     * is, and a bad winner far away is exactly what makes the audio loop. The
     * window bounds both the forward and the backward blast radius of a wrong
     * match.
     *
     * <p>The page's start is what must fall inside the window. A page that
     * begins in the last unit of the window may legitimately continue past it,
     * so {@link Range#lastUnit} can be larger than {@code toUnit}.
     *
     * @param fromUnit first unit searched, inclusive, clamped to the stream
     * @param toUnit   last unit searched, inclusive, clamped to the stream
     * @return the range, or {@code null} when nothing in the window matches
     */
    public Range locateRange(String pageText, int fromUnit, int toUnit) {
        String page = compact(pageText);
        if (page.isEmpty() || stream.isEmpty() || starts.length == 0) {
            return null;
        }
        if (fromUnit > toUnit || toUnit < 0) {
            // An inverted or empty window is empty, not a one-unit search.
            return null;
        }

        int from = Math.max(0, Math.min(fromUnit, starts.length - 1));
        int to = Math.max(from, Math.min(toUnit, starts.length - 1));
        int windowStart = starts[from];
        int windowEnd = ends[to];
        if (windowEnd <= windowStart) {
            // Every unit in the window is empty, so it cannot contain a page.
            return null;
        }

        int at = -1;
        for (int size : PROBE_LENGTHS) {
            int length = Math.min(size, page.length());
            if (length <= 0) {
                break;
            }
            at = indexInWindow(page.substring(0, length), windowStart, windowEnd);
            if (at >= 0) {
                break;
            }
        }
        if (at >= 0) {
            return rangeAt(at, page, false, 1.0);
        }
        return approximate(pageText, page, windowStart, windowEnd);
    }

    /**
     * Finds the exact occurrence closest to {@code anchorUnit}.
     *
     * <p>A selected phrase is often not unique: two people named the same, a
     * repeated line of dialogue, a chapter title quoted in the text. The page
     * the reader selected on is the only reliable disambiguator, so every exact
     * occurrence is scored by its distance from the anchor and the nearest one
     * wins. With no anchor ({@code anchorUnit < 0}) this is the first
     * occurrence, which is the plain whole-book search.
     *
     * <p>Only exact prefixes are considered here. {@link #locateRange(String)}
     * remains the approximate fallback, and its confidence is what the caller
     * checks; an approximate match cannot be trusted to choose between
     * occurrences.
     *
     * @param pageText   selected words, already as they appear on the device
     * @param anchorUnit unit the occurrence should be near, or a negative value
     * @return the nearest exact range, or {@code null} when none exists
     */
    public Range locateRangeNear(String pageText, int anchorUnit) {
        String page = compact(pageText);
        if (page.isEmpty() || stream.isEmpty() || starts.length == 0) {
            return null;
        }
        for (int size : PROBE_LENGTHS) {
            int length = Math.min(size, page.length());
            if (length <= 0) {
                return null;
            }
            String needle = page.substring(0, length);
            int at = stream.indexOf(needle);
            if (at < 0) {
                // The full selection may carry an edition difference the
                // shorter probes tolerate; try the next length like the plain
                // search does.
                continue;
            }
            if (anchorUnit < 0) {
                return rangeAt(at, page, false, 1.0);
            }
            int bestAt = at;
            long bestDistance = Long.MAX_VALUE;
            for (int from = at; from >= 0; from = stream.indexOf(needle, from + 1)) {
                int unit = unitAt(from);
                if (unit < 0) {
                    continue;
                }
                long distance = Math.abs((long) unit - anchorUnit);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestAt = from;
                }
            }
            return rangeAt(bestAt, page, false, 1.0);
        }
        return null;
    }

    /**
     * {@link String#indexOf(String)} bounded to the compacted window.
     *
     * <p>Unbounded {@code indexOf} would scan the rest of the book before
     * admitting the match is outside the window; a book is a few million
     * characters and this runs on every re-anchor.
     */
    private int indexInWindow(String needle, int windowStart, int windowEnd) {
        int last = Math.min(windowEnd, stream.length()) - needle.length();
        for (int i = Math.max(0, windowStart); i <= last; i++) {
            if (stream.startsWith(needle, i)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Rough placement for a page whose exact prefix is missing.
     *
     * <p>The page's leading words are compared, word for word, with windows of
     * the stream taken every {@link #FALLBACK_STRIDE} words. Comparing words
     * rather than characters keeps this cheap and tolerant of the punctuation
     * and hyphenation differences that make an exact prefix fail; skipping the
     * first two and four page words lets a chapter heading or caption that the
     * narration omits fall outside the window.
     *
     * <p>Only the best window above {@link #FALLBACK_THRESHOLD} is accepted. A
     * page from a different edition still matches most content words, while a
     * page from a different book does not.
     *
     * <p>The candidate starts are restricted to the same compacted window as
     * the exact search, so a repeated passage elsewhere in the book cannot win.
     */
    private Range approximate(String pageText, String page, int windowStart, int windowEnd) {
        List<String> pageWords = compactedWords(pageText);
        int count = pageWords.size();
        if (count < FALLBACK_MIN_WORDS) {
            return null;
        }

        int firstWord = firstWordAtOrAfter(windowStart);
        // A word that starts exactly at windowEnd belongs to the next unit,
        // which is outside the window.
        int lastWord = firstWordAtOrAfter(windowEnd) - 1;
        double bestScore = 0.0;
        Range best = null;

        for (int skip : FALLBACK_SKIPS) {
            int window = Math.min(FALLBACK_WORDS, count - skip);
            if (window < FALLBACK_MIN_WORDS) {
                break;
            }
            for (int start = firstWord; start + window - 1 <= lastWord; start += FALLBACK_STRIDE) {
                double score = windowScore(pageWords, skip, start, window);
                if (score <= bestScore) {
                    continue;
                }
                bestScore = score;
                // The window is where the audible part of the page begins.
                // Leading words were skipped precisely because they may not be
                // narrated (a heading or caption), so the page start is the
                // window start rather than a guess before it.
                int at = wordStarts[start];
                if (at >= stream.length()) {
                    at = stream.length() - 1;
                }
                best = rangeAt(at, page, true, score);
            }
        }

        // All skips are compared: a heading shifts the page by a word or two,
        // and a window that starts on the heading can still clear the bar with
        // the following words while pointing at the wrong unit. The skip that
        // aligns the page exactly scores higher and wins.
        return bestScore >= FALLBACK_THRESHOLD ? best : null;
    }

    /** Index of the first stream word starting at or after {@code offset}. */
    private int firstWordAtOrAfter(int offset) {
        int streamWords = wordStarts.length - 1;
        int low = 0;
        int high = streamWords;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (wordStarts[mid] < offset) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return low;
    }

    /** Share of {@code window} page words that agree with the stream window. */
    private double windowScore(List<String> pageWords, int pageWord, int streamWord, int window) {
        double total = 0.0;
        for (int i = 0; i < window; i++) {
            int at = streamWord + i;
            int end = wordStarts[at + 1];
            total += wordScore(wordStarts[at], end, pageWords.get(pageWord + i));
        }
        return total / window;
    }

    /**
     * Similarity of one page word to one stream word, in {@code [0, 1]}.
     *
     * <p>Punctuation is ignored (a compacted word keeps its commas); a shared
     * prefix of {@link #PARTIAL_PREFIX} characters earns half credit, which is
     * enough for hyphenation or an inflected form without letting unrelated
     * words through. No allocation: this runs on every candidate window.
     */
    private double wordScore(int from, int to, String pageWord) {
        if (sameWord(from, to, pageWord)) {
            return 1.0;
        }
        int streamAt = from;
        int pageAt = 0;
        int common = 0;
        while (streamAt < to && pageAt < pageWord.length()) {
            char a = stream.charAt(streamAt);
            char b = pageWord.charAt(pageAt);
            if (!isWordChar(a)) {
                streamAt++;
                continue;
            }
            if (!isWordChar(b)) {
                pageAt++;
                continue;
            }
            if (a != b) {
                break;
            }
            common++;
            streamAt++;
            pageAt++;
        }
        return common >= PARTIAL_PREFIX ? 0.5 : 0.0;
    }

    /** Equality of a stream word span and a page word, ignoring punctuation. */
    private boolean sameWord(int from, int to, String pageWord) {
        int streamAt = from;
        int pageAt = 0;
        while (true) {
            while (streamAt < to && !isWordChar(stream.charAt(streamAt))) {
                streamAt++;
            }
            while (pageAt < pageWord.length() && !isWordChar(pageWord.charAt(pageAt))) {
                pageAt++;
            }
            if (streamAt >= to || pageAt >= pageWord.length()) {
                return streamAt >= to && pageAt >= pageWord.length();
            }
            if (stream.charAt(streamAt) != pageWord.charAt(pageAt)) {
                return false;
            }
            streamAt++;
            pageAt++;
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c);
    }

    /** The page's words, each already compacted. */
    private static List<String> compactedWords(String text) {
        List<String> words = new ArrayList<>();
        if (text == null) {
            return words;
        }
        int from = 0;
        for (int i = 0; i <= text.length(); i++) {
            boolean boundary = i == text.length()
                    || Character.isWhitespace(text.charAt(i))
                    || Character.isSpaceChar(text.charAt(i));
            if (!boundary) {
                continue;
            }
            if (i > from) {
                String word = compact(text.substring(from, i));
                if (!word.isEmpty()) {
                    words.add(word);
                }
            }
            from = i + 1;
        }
        return words;
    }

    /** Builds a range from a compacted stream offset. */
    private Range rangeAt(int at, String page, boolean approximate, double confidence) {
        int first = unitAt(at);
        if (first < 0) {
            return null;
        }

        // The last unit that ends inside the page. A unit straddling the page
        // boundary is not contained, and the one starting after the page is
        // not either.
        int pageEnd = at + page.length();
        int last = first;
        for (int i = first; i < starts.length && starts[i] < pageEnd; i++) {
            if (ends[i] > starts[i] && ends[i] <= pageEnd) {
                last = i;
            }
        }

        // Empty units carry no audio and are skipped by unitAt, so a unit with
        // zero length can only be reported as the fraction origin: 0.
        int span = ends[first] - starts[first];
        double fraction = span <= 0 ? 0.0
                : (double) (at - starts[first]) / (double) span;
        if (fraction < 0.0) {
            fraction = 0.0;
        } else if (fraction >= 1.0) {
            // A page cannot start past the end of the unit that contains it.
            fraction = 0.999999;
        }
        return new Range(first, last, fraction, approximate, confidence);
    }

    /**
     * The generator's compact form: no whitespace, no soft hyphens, lowercase,
     * and typographic punctuation reduced to ASCII.
     */
    public static String compact(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder mapped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case SOFT_HYPHEN:
                    break;
                case '\u2018':
                case '\u2019':
                    mapped.append('\'');
                    break;
                case '\u201c':
                case '\u201d':
                    mapped.append('"');
                    break;
                case '\u2013':
                case '\u2014':
                    mapped.append('-');
                    break;
                case '\u2026':
                    mapped.append("...");
                    break;
                case '\u00a0':
                    mapped.append(' ');
                    break;
                default:
                    mapped.append(c);
                    break;
            }
        }

        String lowered = mapped.toString().toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lowered.length());
        for (int i = 0; i < lowered.length(); i++) {
            char c = lowered.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * The audiobook directory name for a Kindle book path.
     *
     * <p>Basename without {@code .epub}, lowercased, every run of characters
     * outside {@code [a-z0-9]} replaced by one {@code -}, ends trimmed.
     * Non-ASCII letters deliberately count as non-alphanumeric:
     * {@code Daniel Suárez - Daemon.epub} becomes {@code daniel-su-rez-daemon}.
     */
    public static String slugFor(String bookPath) {
        if (bookPath == null) {
            return "";
        }
        String name = bookPath;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.toLowerCase(Locale.ROOT).endsWith(".epub")) {
            name = name.substring(0, name.length() - ".epub".length());
        }
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        int start = 0;
        int end = slug.length();
        while (start < end && slug.charAt(start) == '-') {
            start++;
        }
        while (end > start && slug.charAt(end - 1) == '-') {
            end--;
        }
        return slug.substring(start, end);
    }
}
