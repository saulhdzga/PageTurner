package dev.pageturner.core

import org.json.JSONObject

/**
 * A snapshot of the Kindle's reading state, from the `status` command.
 *
 * [battery] and [light] are `-1` when the device cannot report them; that is
 * the plugin's "unknown", not a real reading.
 *
 * [title], [charging], [screen] and [version] were added for the heartbeat. A
 * plugin that predates them answers without those keys, so they default to
 * empty/false and no caller has to special-case an old build.
 */
class KindleStatus private constructor(
    // @JvmField keeps these as real fields: app/ is still Java and reads
    // `state.book` directly.
    @JvmField val inBook: Boolean,
    @JvmField val book: String,
    /** Document metadata title, empty on a plugin that does not report one. */
    @JvmField val title: String,
    @JvmField val page: Int,
    @JvmField val pages: Int,
    @JvmField val percent: Int,
    @JvmField val battery: Int,
    /** On external power: actively charging or already full. */
    @JvmField val charging: Boolean,
    @JvmField val light: Int,
    /** `"awake"`, `"sleeping"`, or empty on an old plugin. */
    @JvmField val screen: String,
    /** Plugin build string, empty on an old plugin. */
    @JvmField val version: String,
) {

    /** True only when the plugin explicitly reported the screensaver. */
    fun isSleeping(): Boolean {
        return "sleeping".equals(screen, ignoreCase = true)
    }

    /**
     * True only when the plugin explicitly reported the screen on.
     *
     * An old plugin reports no screen at all, which is neither state: the
     * heartbeat must leave the session alone rather than invent a wake.
     */
    fun isAwake(): Boolean {
        return "awake".equals(screen, ignoreCase = true)
    }

    /** The metadata title when the plugin sent one, else the file name. */
    fun title(): String {
        val trimmedTitle = title.trim { it <= ' ' }
        if (trimmedTitle.isNotEmpty()) {
            return trimmedTitle
        }
        val slash = book.lastIndexOf('/')
        return if (slash >= 0) book.substring(slash + 1) else book
    }

    override fun toString(): String {
        if (!inBook) {
            return "no book open"
        }
        return "${title()} $page/$pages ($percent%)"
    }

    companion object {

        /**
         * Reads a status reply.
         *
         * Only `opt*` accessors are used, so a missing field degrades to a
         * default instead of throwing.
         */
        @JvmStatic
        fun fromJson(json: JSONObject): KindleStatus {
            return KindleStatus(
                json.optBoolean("in_book", false),
                json.optString("book", ""),
                json.optString("title", ""),
                json.optInt("page", 0),
                json.optInt("pages", 0),
                json.optInt("percent", 0),
                json.optInt("battery", -1),
                json.optBoolean("charging", false),
                json.optInt("light", -1),
                json.optString("screen", ""),
                json.optString("version", ""),
            )
        }
    }
}
