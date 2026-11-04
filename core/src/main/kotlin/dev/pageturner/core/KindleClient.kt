package dev.pageturner.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

import java.io.IOException

/**
 * Typed access to the Kindle control plugin.
 *
 * All methods talk to [Protocol.PORT]. They throw [IOException] for transport
 * problems and malformed replies alike, so callers only need one catch: a
 * Kindle that is asleep and one that answers nonsense are both "the device did
 * not give me a usable answer".
 *
 * Every throwing method keeps an explicit `@Throws(IOException::class)`.
 * Kotlin does not record checked exceptions in bytecode on its own, and app/ is
 * still Java: without it, `catch (IOException e)` around these calls becomes
 * "exception is never thrown" and the app stops compiling.
 */
class KindleClient private constructor() {

    companion object {

        /** `ls` over a large library is a few KB and slower than a page turn. */
        private const val TIMEOUT_MS = 6000

        /** Switching documents makes KOReader parse and lay out the book. */
        private const val OPEN_TIMEOUT_MS = 15000

        /** The device is downloading the file itself over its own connection. */
        private const val FETCH_TIMEOUT_MS = 90000

        @JvmStatic
        @Throws(IOException::class)
        fun status(host: String?): KindleStatus {
            return KindleStatus.fromJson(parseObject(request(host, Protocol.CMD_STATUS)))
        }

        /** The words visible on the page on screen, for read-along. */
        @JvmStatic
        @Throws(IOException::class)
        fun pageText(host: String?): PageText {
            return PageText.fromJson(parseObject(request(host, Protocol.CMD_TEXT)))
        }

        /** Books physically present under /mnt/us/documents. */
        @JvmStatic
        @Throws(IOException::class)
        fun installed(host: String?): List<BookEntry> {
            return parseBooks(request(host, Protocol.CMD_LS))
        }

        /** Recently opened books, most recent first. Not the installed set. */
        @JvmStatic
        @Throws(IOException::class)
        fun recent(host: String?): List<BookEntry> {
            return parseBooks(request(host, Protocol.CMD_LIST))
        }

        /**
         * Open a book by absolute device path.
         *
         * @return the plugin's reply, e.g. `ok:switchDocument`
         */
        @JvmStatic
        @Throws(IOException::class)
        fun open(host: String?, path: String?): String {
            val trimmedPath = path?.trim { it <= ' ' }
            if (trimmedPath == null || trimmedPath.isEmpty()) {
                throw IOException("empty path")
            }
            val reply = Protocol.request(
                host,
                Protocol.CMD_OPEN + " " + trimmedPath,
                OPEN_TIMEOUT_MS,
                Protocol.MAX_REPLY_JSON,
            )
            if (reply.startsWith("error")) {
                throw Protocol.failure(reply)
            }
            return reply
        }

        /**
         * Asks the Kindle to pull a book from CWA.
         *
         * The device does the download, using the credentials it already stores
         * for cwasync, so the file never passes through the phone.
         *
         * @return the plugin's reply, e.g. `ok: saved x.epub`
         */
        @JvmStatic
        @Throws(IOException::class)
        fun fetch(host: String?, url: String?, filename: String?): String {
            if (url == null || !url.startsWith("http")) {
                throw IOException("bad url")
            }
            val trimmedFilename = filename?.trim { it <= ' ' }
            if (trimmedFilename == null || trimmedFilename.isEmpty()) {
                throw IOException("bad filename")
            }
            val reply = Protocol.request(
                host,
                Protocol.CMD_FETCH + " " + url + "|" + trimmedFilename,
                FETCH_TIMEOUT_MS,
                Protocol.MAX_REPLY_JSON,
            )
            if (reply.startsWith("error")) {
                throw Protocol.failure(reply)
            }
            return reply
        }

        /** Deletes a book from the device. The CWA copy is untouched. */
        @JvmStatic
        @Throws(IOException::class)
        fun remove(host: String?, path: String?): String {
            val trimmedPath = path?.trim { it <= ' ' }
            if (trimmedPath == null || trimmedPath.isEmpty()) {
                throw IOException("empty path")
            }
            val reply = Protocol.request(
                host,
                Protocol.CMD_RM + " " + trimmedPath,
                TIMEOUT_MS,
                Protocol.MAX_REPLY_JSON,
            )
            if (reply.startsWith("error")) {
                throw Protocol.failure(reply)
            }
            return reply
        }

        /** Reading progress, read from the device's sidecar files. */
        @JvmStatic
        @Throws(IOException::class)
        fun progress(host: String?): List<ProgressEntry> {
            val raw = request(host, Protocol.CMD_PROGRESS)
            val entries = ArrayList<ProgressEntry>()
            try {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    entries.add(
                        ProgressEntry(
                            item.optString("name"),
                            item.optString("file"),
                            item.optInt("percent", 0),
                            item.optBoolean("finished", false),
                        ),
                    )
                }
            } catch (e: JSONException) {
                throw IOException("unparsable progress: " + truncate(raw), e)
            }
            return entries
        }

        @Throws(IOException::class)
        private fun request(host: String?, command: String): String {
            val reply = Protocol.request(host, command, TIMEOUT_MS, Protocol.MAX_REPLY_JSON)
            if (reply.startsWith("error")) {
                throw Protocol.failure(reply)
            }
            return reply
        }

        @Throws(IOException::class)
        private fun parseObject(raw: String): JSONObject {
            try {
                return JSONObject(raw)
            } catch (e: JSONException) {
                throw IOException("unparsable reply: " + truncate(raw), e)
            }
        }

        @Throws(IOException::class)
        private fun parseBooks(raw: String): List<BookEntry> {
            val books = ArrayList<BookEntry>()
            try {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    books.add(BookEntry(item.optString("name"), item.optString("file")))
                }
            } catch (e: JSONException) {
                throw IOException("unparsable book list: " + truncate(raw), e)
            }
            return books
        }

        private fun truncate(raw: String?): String {
            if (raw == null) {
                return "null"
            }
            return if (raw.length <= 120) raw else raw.substring(0, 120) + "..."
        }
    }
}
