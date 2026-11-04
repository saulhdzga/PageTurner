package dev.pageturner.core

import org.json.JSONObject

/**
 * The words visible on the Kindle's current page, from the `text` command.
 *
 * The reply is single-line JSON: the plugin replaces control characters with
 * spaces before quoting. Missing fields degrade to empty strings and zero,
 * matching [KindleStatus].
 */
class PageText private constructor(
    // @JvmField: app/ is Java and reads `page.text`, `page.page`, ...
    @JvmField val page: Int,
    @JvmField val pages: Int,
    @JvmField val chars: Int,
    @JvmField val pos0: String,
    @JvmField val pos1: String,
    @JvmField val text: String,
) {

    fun isEmpty(): Boolean {
        // Match Java String.trim(): only characters <= U+0020 are stripped.
        return text.trim { it <= ' ' }.isEmpty()
    }

    override fun toString(): String {
        return "page $page/$pages ($chars chars)"
    }

    companion object {

        @JvmStatic
        fun fromJson(json: JSONObject): PageText {
            return PageText(
                json.optInt("page", 0),
                json.optInt("pages", 0),
                json.optInt("chars", 0),
                json.optString("pos0", ""),
                json.optString("pos1", ""),
                json.optString("text", ""),
            )
        }
    }
}
