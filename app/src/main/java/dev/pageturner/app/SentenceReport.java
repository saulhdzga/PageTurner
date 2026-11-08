package dev.pageturner.app;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The listener's defect reports for one audiobook.
 *
 * <p>The file lives beside {@code alignment.json} inside
 * {@code files/audiobooks/<slug>/}, so deleting the audiobook deletes its
 * reports too: a report is useless without the render it points at, and a
 * folder plus a stray report elsewhere would be state nobody cleans up.
 *
 * <p>Reports are keyed by unit index and deduplicated: a second report of the
 * same sentence bumps {@code count} instead of appending a copy, because the
 * render host only needs to know which units are bad and how insistent the
 * listener was about each.
 */
final class SentenceReport {

    static final String FILE_NAME = "reports.json";
    private static final String TAG = "PageTurner/media";
    /** Bumped only when the shape changes incompatibly. */
    private static final int SCHEMA = 1;

    /**
     * What was on screen when the reader pressed Report.
     *
     * <p>A plain snapshot rather than a reference to alignment or player state:
     * it is filled on the UI thread and then written on a worker, and the
     * player must never be read from anywhere but the thread that owns it.
     */
    static final class Mark {
        final int unit;
        final int chapter;
        final int paragraph;
        /** Ordinal within the paragraph, or -1 when the alignment has none. */
        final int sentence;
        final String text;

        Mark(int unit, int chapter, int paragraph, int sentence, String text) {
            this.unit = unit;
            this.chapter = chapter;
            this.paragraph = paragraph;
            this.sentence = sentence;
            this.text = text == null ? "" : text;
        }
    }

    /** One row of {@link #FILE_NAME}; immutable so a read cannot alias a write. */
    static final class Entry {
        final int unit;
        final int chapter;
        final int paragraph;
        final int sentence;
        final String text;
        final int count;
        final String firstReported;
        final String lastReported;

        Entry(int unit, int chapter, int paragraph, int sentence, String text,
              int count, String firstReported, String lastReported) {
            this.unit = unit;
            this.chapter = chapter;
            this.paragraph = paragraph;
            this.sentence = sentence;
            this.text = text == null ? "" : text;
            this.count = count;
            this.firstReported = firstReported;
            this.lastReported = lastReported;
        }

        /** Same unit, one more report, keeping the first sighting. */
        Entry plusOne(String at) {
            return new Entry(unit, chapter, paragraph, sentence, text,
                    count + 1, firstReported, at);
        }

        JSONObject toJson() throws JSONException {
            JSONObject json = new JSONObject();
            json.put("unit", unit);
            json.put("chapter", chapter);
            json.put("paragraph", paragraph);
            json.put("sentence", sentence);
            json.put("text", text);
            json.put("count", count);
            json.put("firstReported", firstReported);
            json.put("lastReported", lastReported);
            return json;
        }

        static Entry fromJson(JSONObject json) {
            return new Entry(
                    json.optInt("unit", -1),
                    json.optInt("chapter", -1),
                    json.optInt("paragraph", -1),
                    json.optInt("sentence", -1),
                    json.optString("text", ""),
                    Math.max(1, json.optInt("count", 1)),
                    json.optString("firstReported", ""),
                    json.optString("lastReported", ""));
        }
    }

    private SentenceReport() {
    }

    static File fileFor(File bookDir) {
        return new File(bookDir, FILE_NAME);
    }

    /**
     * Adds one report and returns how many times that unit has now been
     * reported.
     *
     * <p>Synchronised because read-merge-write is not atomic on its own: two
     * callers would each read the old file and one count would be lost. The one
     * caller in this app already runs on a single-threaded executor, so the
     * lock costs nothing and states the invariant.
     *
     * @throws IOException when the file could not be read back or replaced; the
     *         previous file is left untouched in that case
     */
    static synchronized int record(File bookDir, String bookTitle, Mark mark,
                                   long nowMs) throws IOException {
        String at = iso(nowMs);
        List<Entry> entries = read(bookDir);
        int count = 1;
        boolean merged = false;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.unit != mark.unit) {
                continue;
            }
            Entry updated = entry.plusOne(at);
            entries.set(i, updated);
            count = updated.count;
            merged = true;
            break;
        }
        if (!merged) {
            entries.add(new Entry(mark.unit, mark.chapter, mark.paragraph,
                    mark.sentence, mark.text, 1, at, at));
        }
        write(bookDir, bookTitle, entries);
        return count;
    }

    /**
     * Reads the entries, or an empty list when there is no usable file.
     *
     * <p>An unreadable file is treated as empty instead of blocking new
     * reports: it is already lost data, and refusing to record the next defect
     * would not bring it back.
     */
    private static List<Entry> read(File bookDir) {
        File file = fileFor(bookDir);
        List<Entry> entries = new ArrayList<>();
        if (!file.isFile()) {
            return entries;
        }
        try {
            JSONObject root = new JSONObject(readText(file));
            if (root.optInt("schema", 0) != SCHEMA) {
                Log.w(TAG, "reports: ignoring " + file + ": unsupported schema "
                        + root.optInt("schema", 0));
                return entries;
            }
            JSONArray array = root.optJSONArray("reports");
            if (array == null) {
                return entries;
            }
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item != null && item.optInt("unit", -1) >= 0) {
                    entries.add(Entry.fromJson(item));
                }
            }
        } catch (IOException | JSONException e) {
            Log.w(TAG, "reports: ignoring unreadable " + file + ": " + e.getMessage());
            return new ArrayList<>();
        }
        return entries;
    }

    /**
     * Writes the whole file through a {@code .part} sibling and renames it into
     * place.
     *
     * <p>The rename is the commit point: {@code reports.json} is either the old
     * complete file or the new complete file, never a truncated one, even if
     * the process dies mid-write. The rename target is not deleted first for
     * the same reason — on this platform {@code renameTo} replaces in one
     * step, and deleting first would open a window with no file at all.
     */
    private static void write(File bookDir, String bookTitle, List<Entry> entries)
            throws IOException {
        // The file is a set keyed by unit; a stable order makes two exports
        // comparable and the diff of two reports readable.
        entries.sort((a, b) -> Integer.compare(a.unit, b.unit));
        JSONObject root = new JSONObject();
        String text;
        try {
            root.put("schema", SCHEMA);
            root.put("book", bookTitle == null ? "" : bookTitle);
            JSONArray array = new JSONArray();
            for (Entry entry : entries) {
                array.put(entry.toJson());
            }
            root.put("reports", array);
            text = root.toString(2) + "\n";
        } catch (JSONException e) {
            throw new IOException("cannot build reports.json: " + e.getMessage(), e);
        }

        File file = fileFor(bookDir);
        File part = new File(bookDir, FILE_NAME + ".part");
        try (FileOutputStream out = new FileOutputStream(part);
             Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
            writer.write(text);
            writer.flush();
            // Flushed to the file descriptor, not yet to the disk. Without the
            // sync a power loss could leave the renamed file pointing at blocks
            // that were never written, which is the one corruption the atomic
            // rename alone cannot prevent.
            out.getFD().sync();
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        if (!part.renameTo(file)) {
            part.delete();
            throw new IOException("could not replace " + file.getName());
        }
    }

    /**
     * UTC, second precision, no locale digits: the render host reads this file
     * on another machine, and a local zone would be ambiguous.
     */
    private static String iso(long nowMs) {
        SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(nowMs));
    }

    private static String readText(File file) throws IOException {
        StringBuilder text = new StringBuilder();
        try (Reader reader = new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                text.append(buffer, 0, read);
            }
        }
        return text.toString();
    }
}
