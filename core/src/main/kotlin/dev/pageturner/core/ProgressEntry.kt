package dev.pageturner.core

/**
 * Reading progress for one book, read from the device's KOReader sidecar.
 *
 * CWA publishes no per-book progress over OPDS, so this is the only honest
 * source: `percent_finished` from `<book>.sdr/metadata.<ext>.lua`.
 */
class ProgressEntry(name: String?, path: String?, percent: Int, finished: Boolean) {

    // @JvmField: app/ is Java and reads these as fields. Nullable constructor
    // parameters preserve the Java `null -> ""` normalisation.
    @JvmField
    val name: String = name ?: ""

    @JvmField
    val path: String = path ?: ""

    @JvmField
    val percent: Int = percent

    /** KOReader recorded the book as finished. */
    @JvmField
    val finished: Boolean = finished

    fun baseName(): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }
}
