package dev.pageturner.core;

import java.util.ArrayList;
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
 * <p>Pure Java: no Android imports, so the matching can be reasoned about and
 * tested without a device.
 */
public final class PageMatcher {

    /** Prefix lengths tried, longest first, before declaring the page unknown. */
    private static final int[] PROBE_LENGTHS = {150, 120, 80, 60, 40};

    private static final char SOFT_HYPHEN = '\u00ad';

    private final String stream;
    /** Compacted offset where each unit starts. */
    private final int[] starts;
    /** Compacted offset just past each unit. */
    private final int[] ends;

    private PageMatcher(String stream, int[] starts, int[] ends) {
        this.stream = stream;
        this.starts = starts;
        this.ends = ends;
    }

    /**
     * Builds the compacted stream of all units, with the offset-to-unit map.
     */
    public static PageMatcher of(List<String> unitTexts) {
        List<String> texts = unitTexts == null ? new ArrayList<>() : unitTexts;
        StringBuilder builder = new StringBuilder();
        int[] starts = new int[texts.size()];
        int[] ends = new int[texts.size()];
        for (int i = 0; i < texts.size(); i++) {
            starts[i] = builder.length();
            builder.append(compact(texts.get(i)));
            ends[i] = builder.length();
        }
        return new PageMatcher(builder.toString(), starts, ends);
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

        Range(int firstUnit, int lastUnit, double firstFraction) {
            this.firstUnit = firstUnit;
            this.lastUnit = lastUnit;
            this.firstFraction = firstFraction;
        }
    }

    /**
     * Finds the unit range covered by a rendered page.
     *
     * @return {@code {firstUnit, lastUnit}}, or {@code null} when no prefix of
     *         the page appears in the audiobook text
     */
    public int[] locate(String pageText) {
        Range range = locateRange(pageText);
        return range == null ? null : new int[]{range.firstUnit, range.lastUnit};
    }

    /**
     * Finds the unit range covered by a rendered page, including the position
     * of the page's first character inside its first unit.
     *
     * @return the range, or {@code null} when no prefix of the page appears in
     *         the audiobook text
     */
    public Range locateRange(String pageText) {
        String page = compact(pageText);
        if (page.isEmpty() || stream.isEmpty()) {
            return null;
        }

        int at = -1;
        for (int size : PROBE_LENGTHS) {
            int length = Math.min(size, page.length());
            if (length <= 0) {
                break;
            }
            at = stream.indexOf(page.substring(0, length));
            if (at >= 0) {
                break;
            }
        }
        if (at < 0) {
            return null;
        }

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
        return new Range(first, last, fraction);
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
