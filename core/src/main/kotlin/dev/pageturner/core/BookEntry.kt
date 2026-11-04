package dev.pageturner.core

/**
 * One book known to the Kindle.
 *
 * `name` is the file name, which is what a catalogue match has to work with:
 * Calibre's OPDS titles and the on-device file names are not identical, so
 * callers normalise before comparing.
 */
class BookEntry(name: String?, path: String?) {

    // @JvmField: app/ is Java and reads `entry.name` / `entry.path` as fields,
    // and constructs these with `new BookEntry(...)`. The constructor keeps
    // nullable parameters so a Java `null` still degrades to "" as before.
    @JvmField
    val name: String = name ?: ""

    @JvmField
    val path: String = path ?: ""

    /** File name without its extension, for fuzzy catalogue matching. */
    fun baseName(): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    override fun toString(): String {
        return name
    }
}
