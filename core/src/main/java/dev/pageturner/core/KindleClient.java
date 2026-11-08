package dev.pageturner.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Typed access to the Kindle control plugin.
 *
 * <p>All methods talk to {@link Protocol#PORT}. They throw {@link IOException}
 * for transport problems and malformed replies alike, so callers only need one
 * catch: a Kindle that is asleep and one that answers nonsense are both "the
 * device did not give me a usable answer".
 */
public final class KindleClient {

    /** `ls` over a large library is a few KB and slower than a page turn. */
    private static final int TIMEOUT_MS = 6000;
    /** Switching documents makes KOReader parse and lay out the book. */
    private static final int OPEN_TIMEOUT_MS = 15000;
    /** The device is downloading the file itself over its own connection. */
    private static final int FETCH_TIMEOUT_MS = 90000;

    private KindleClient() {
    }

    public static KindleStatus status(String host) throws IOException {
        return KindleStatus.fromJson(parseObject(request(host, Protocol.CMD_STATUS)));
    }

    /** The words visible on the page on screen, for read-along. */
    public static PageText pageText(String host) throws IOException {
        return PageText.fromJson(parseObject(request(host, Protocol.CMD_TEXT)));
    }

    /** Books physically present under /mnt/us/documents. */
    public static List<BookEntry> installed(String host) throws IOException {
        return parseBooks(request(host, Protocol.CMD_LS));
    }

    /** Recently opened books, most recent first. Not the installed set. */
    public static List<BookEntry> recent(String host) throws IOException {
        return parseBooks(request(host, Protocol.CMD_LIST));
    }

    /**
     * Open a book by absolute device path.
     *
     * @return the plugin's reply, e.g. {@code ok:switchDocument}
     */
    public static String open(String host, String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            throw new IOException("empty path");
        }
        String reply = Protocol.request(host, Protocol.CMD_OPEN + " " + path.trim(),
                OPEN_TIMEOUT_MS, Protocol.MAX_REPLY_JSON);
        if (reply.startsWith("error")) {
            throw Protocol.failure(reply);
        }
        return reply;
    }

    /**
     * Asks the Kindle to pull a book from CWA.
     *
     * <p>The device does the download, using the credentials it already stores
     * for cwasync, so the file never passes through the phone.
     *
     * @return the plugin's reply, e.g. {@code ok: saved x.epub}
     */
    public static String fetch(String host, String url, String filename) throws IOException {
        if (url == null || !url.startsWith("http")) {
            throw new IOException("bad url");
        }
        if (filename == null || filename.trim().isEmpty()) {
            throw new IOException("bad filename");
        }
        String reply = Protocol.request(host,
                Protocol.CMD_FETCH + " " + url + "|" + filename.trim(),
                FETCH_TIMEOUT_MS, Protocol.MAX_REPLY_JSON);
        if (reply.startsWith("error")) {
            throw Protocol.failure(reply);
        }
        return reply;
    }

    /** Deletes a book from the device. The CWA copy is untouched. */
    public static String remove(String host, String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            throw new IOException("empty path");
        }
        String reply = Protocol.request(host, Protocol.CMD_RM + " " + path.trim(),
                TIMEOUT_MS, Protocol.MAX_REPLY_JSON);
        if (reply.startsWith("error")) {
            throw Protocol.failure(reply);
        }
        return reply;
    }

    /** Reading progress, read from the device's sidecar files. */
    public static List<ProgressEntry> progress(String host) throws IOException {
        String raw = request(host, Protocol.CMD_PROGRESS);
        List<ProgressEntry> entries = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                entries.add(new ProgressEntry(
                        item.optString("name"),
                        item.optString("file"),
                        item.optInt("percent", 0),
                        item.optBoolean("finished", false)));
            }
        } catch (JSONException e) {
            throw new IOException("unparsable progress: " + truncate(raw), e);
        }
        return entries;
    }

    private static String request(String host, String command) throws IOException {
        String reply = Protocol.request(host, command, TIMEOUT_MS, Protocol.MAX_REPLY_JSON);
        if (reply.startsWith("error")) {
            throw Protocol.failure(reply);
        }
        return reply;
    }

    private static JSONObject parseObject(String raw) throws IOException {
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            throw new IOException("unparsable reply: " + truncate(raw), e);
        }
    }

    private static List<BookEntry> parseBooks(String raw) throws IOException {
        List<BookEntry> books = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                books.add(new BookEntry(item.optString("name"), item.optString("file")));
            }
        } catch (JSONException e) {
            throw new IOException("unparsable book list: " + truncate(raw), e);
        }
        return books;
    }

    private static String truncate(String raw) {
        if (raw == null) {
            return "null";
        }
        return raw.length() <= 120 ? raw : raw.substring(0, 120) + "...";
    }
}
