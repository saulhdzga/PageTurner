package dev.pageturner.core

import java.util.Locale

/**
 * Ranks the acquisition links of an OPDS entry by how readable they are.
 *
 * An OPDS entry is one book, not one file: Calibre-Web emits a single entry
 * with one acquisition link per available format. The order of those links
 * follows Calibre's data table, which is insertion order and therefore
 * arbitrary from the client's point of view.
 *
 * Audio is never a reading format here: audiobooks are discovered through the
 * app's own catalogue, not through the OPDS ebook feed.
 */
class OpdsLinks private constructor() {

    companion object {

        /** Never a reading file: the app discovers audiobooks through its own catalog. */
        const val NOT_READABLE = -1

        /**
         * Higher is a better reading format; [NOT_READABLE] for audio.
         *
         * Comparison is case-insensitive and null-safe. An empty type is kept
         * but ranked below any explicitly recognised format.
         */
        @JvmStatic
        fun rank(mimeType: String?): Int {
            if (mimeType == null) {
                return 5
            }
            // Match Java String.trim(): only characters <= U+0020 are stripped.
            val type = mimeType.trim { it <= ' ' }.lowercase(Locale.ROOT)
            if (type.isEmpty()) {
                return 5
            }
            if (type.startsWith("audio/") ||
                "application/ogg" == type ||
                "application/x-m4b" == type
            ) {
                return NOT_READABLE
            }
            if (type.contains("epub")) {
                return 40
            }
            if (type.contains("pdf")) {
                return 30
            }
            return 10
        }
    }
}
