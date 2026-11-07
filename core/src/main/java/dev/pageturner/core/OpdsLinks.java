package dev.pageturner.core;

/**
 * Ranks the acquisition links of an OPDS entry by how readable they are.
 *
 * <p>An OPDS entry is one <em>book</em>, not one <em>file</em>: Calibre-Web
 * emits a single {@code <entry>} with one
 * {@code <link rel="http://opds-spec.org/acquisition">} per available format.
 * The order of those links follows the order of Calibre's {@code data} table,
 * which is insertion order and therefore arbitrary from the client's point of
 * view. Taking "the last acquisition link" as the download target therefore
 * silently swaps the ebook for a different format as soon as a second file
 * exists — for example an M4B audiobook added next to the EPUB. The download
 * then points at a multi-hundred-megabyte audio file the reader cannot open.
 *
 * <p>So the parser ranks every acquisition link and keeps the best one. Audio
 * is never a reading format here: audiobooks are discovered through the app's
 * own catalogue, not through the OPDS ebook feed.
 */
public final class OpdsLinks {

    /** Never a reading file: the app discovers audiobooks through its own catalog. */
    public static final int NOT_READABLE = -1;

    private OpdsLinks() {
    }

    /**
     * Higher is a better reading format; {@link #NOT_READABLE} for audio.
     *
     * <p>Comparison is case-insensitive and null-safe. An empty type is not
     * proof of anything: Calibre-Web omits {@code type} on some links, so such
     * a link is kept but ranked below any explicitly recognised format.
     *
     * @param mimeType the {@code type} attribute of an acquisition link, may be null
     * @return 40 for EPUB, 30 for PDF, 10 for any other non-empty type, 5 for a
     *     missing/empty type, or {@link #NOT_READABLE} for audio
     */
    public static int rank(String mimeType) {
        if (mimeType == null) {
            return 5;
        }
        String type = mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        if (type.isEmpty()) {
            return 5;
        }
        if (type.startsWith("audio/")
                || "application/ogg".equals(type)
                || "application/x-m4b".equals(type)) {
            return NOT_READABLE;
        }
        if (type.contains("epub")) {
            return 40;
        }
        if (type.contains("pdf")) {
            return 30;
        }
        return 10;
    }
}
