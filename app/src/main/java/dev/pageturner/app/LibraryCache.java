package dev.pageturner.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.pageturner.core.BookEntry;
import dev.pageturner.core.ProgressEntry;

/**
 * The library as it was last assembled, kept between launches.
 *
 * <p>A cold library screen used to wait on a Kindle walk and two HTTP calls
 * before it showed a single row. A local copy is not just faster: it is the only
 * thing on screen when the Kindle is asleep or CWA is unreachable, which is
 * exactly when a reader is most likely to open it.
 *
 * <p>The file name is a hash of the backend, its address, and its user, so
 * pointing the app at another library selects another file. Nothing secret is
 * stored: no password, no access token, and the hash is derived from the
 * identifying values, not the credentials.
 */
final class LibraryCache {

    private static final int VERSION = 2;
    private static final String PREFIX = "library-cache-";
    private static final String SUFFIX = ".json";

    private LibraryCache() {
    }

    /**
     * One snapshot. Null lists keep their meaning: no device / no catalogue /
     * no audiobook index. {@code deviceAnswered} records whether the Kindle
     * answered the refresh that produced {@code installed}, so a cached stale
     * device list can never be mistaken for an authoritative one.
     */
    static final class State {
        final List<BookEntry> installed;
        final List<CwaClient.CwaBook> catalog;
        final List<CwaClient.CwaBook> missing;
        final List<ProgressEntry> progress;
        final Map<String, CwaClient.MetaEntry> meta;
        final List<AudiobookCatalog.Entry> audiobooks;
        final boolean deviceAnswered;
        /** Content hash, so a refresh can tell "same library" from "new books". */
        final String hash;

        private State(List<BookEntry> installed, List<CwaClient.CwaBook> catalog,
                      List<CwaClient.CwaBook> missing, List<ProgressEntry> progress,
                      Map<String, CwaClient.MetaEntry> meta,
                      List<AudiobookCatalog.Entry> audiobooks, boolean deviceAnswered,
                      String hash) {
            this.installed = installed;
            this.catalog = catalog;
            this.missing = missing;
            this.progress = progress;
            this.meta = meta;
            this.audiobooks = audiobooks;
            this.deviceAnswered = deviceAnswered;
            this.hash = hash == null ? "" : hash;
        }

        boolean hasData() {
            return installed != null || catalog != null || audiobooks != null;
        }
    }

    static State create(List<BookEntry> installed, List<CwaClient.CwaBook> catalog,
                        List<CwaClient.CwaBook> missing, List<ProgressEntry> progress,
                        Map<String, CwaClient.MetaEntry> meta,
                        List<AudiobookCatalog.Entry> audiobooks, boolean deviceAnswered) {
        State state = new State(installed, catalog, missing, progress, meta,
                audiobooks, deviceAnswered, "");
        return new State(installed, catalog, missing, progress, meta,
                audiobooks, deviceAnswered, sha256(signature(state)));
    }

    /** File-name-safe identity for one CWA account. */
    static String key(String url, String user) {
        return sha256((url == null ? "" : url.trim())
                + "\n" + (user == null ? "" : user.trim()));
    }

    /**
     * File-name-safe identity for one account on one backend.
     *
     * <p>The backend is part of the hash because the same host can serve both
     * catalogues, and a snapshot built from one of them is not a stale copy of
     * the other. CWA deliberately keeps the two-argument key above, so caches
     * written before the backend preference existed are still found — reading
     * an old entry as CWA is the only sensible interpretation of it.
     */
    static String key(String backend, String url, String user) {
        String name = backend == null ? "" : backend.trim();
        if (name.isEmpty() || "cwa".equalsIgnoreCase(name)) {
            return key(url, user);
        }
        return sha256(name + "\n"
                + (url == null ? "" : url.trim())
                + "\n" + (user == null ? "" : user.trim()));
    }

    static State read(File dir, String key) {
        File file = fileFor(dir, key);
        if (!file.isFile()) {
            return null;
        }
        try {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[8192];
            try (Reader reader = new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8)) {
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    text.append(buffer, 0, read);
                }
            }
            JSONObject root = new JSONObject(text.toString());
            if (root.optInt("version") != VERSION) {
                return null;
            }
            return new State(
                    root.isNull("installed") ? null : booksFrom(root.getJSONArray("installed")),
                    root.isNull("catalog") ? null : catalogFrom(root.getJSONArray("catalog")),
                    root.isNull("missing") ? null : catalogFrom(root.getJSONArray("missing")),
                    root.isNull("progress") ? null : progressFrom(root.getJSONArray("progress")),
                    metaFrom(root.optJSONObject("meta")),
                    root.isNull("audiobooks")
                            ? null : audiobooksFrom(root.getJSONArray("audiobooks")),
                    root.optBoolean("device_answered", false),
                    root.optString("hash"));
        } catch (Exception e) {
            // A truncated or older cache is the same thing as no cache. The
            // network path is still there, so there is nothing to report.
            return null;
        }
    }

    static void write(File dir, String key, State state, java.util.Set<String> keepKeys) {
        if (state == null || !state.hasData()) {
            return;
        }
        File file = fileFor(dir, key);
        File tmp = new File(dir, file.getName() + ".tmp");
        try (Writer writer = new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            writer.write(toJson(state).toString());
        } catch (Exception e) {
            tmp.delete();
            return;
        }
        // Rename so a crash mid-write cannot leave a half file that parses as
        // an empty library.
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) {
                tmp.delete();
            }
        }
        prune(dir, file.getName(), keepKeys);
    }

    private static File fileFor(File dir, String key) {
        return new File(dir, PREFIX + key + SUFFIX);
    }

    /**
     * Drops caches for accounts and backends that are no longer configured.
     * The caller passes every configured identity so switching backend keeps
     * the other offline library instead of deleting it.
     */
    private static void prune(File dir, String keepFile, java.util.Set<String> keepKeys) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) {
                continue;
            }
            String key = name.substring(PREFIX.length(), name.length() - SUFFIX.length());
            boolean keep = name.equals(keepFile)
                    || (keepKeys != null && keepKeys.contains(key));
            if (!keep) {
                file.delete();
            }
        }
    }

    // --------------------------------------------------------------- json

    private static JSONObject toJson(State state) throws JSONException {
        JSONObject root = new JSONObject();
        root.put("version", VERSION);
        root.put("hash", state.hash);
        // Informational only; the file's usefulness is decided by its content.
        root.put("saved_at", System.currentTimeMillis());
        root.put("installed", state.installed == null ? JSONObject.NULL : booksToJson(state.installed));
        root.put("catalog", state.catalog == null ? JSONObject.NULL : catalogToJson(state.catalog));
        root.put("missing", catalogToJson(state.missing));
        root.put("progress", progressToJson(state.progress));
        root.put("meta", metaToJson(state.meta));
        root.put("audiobooks", state.audiobooks == null
                ? JSONObject.NULL : audiobooksToJson(state.audiobooks));
        root.put("device_answered", state.deviceAnswered);
        return root;
    }

    private static JSONArray booksToJson(List<BookEntry> books) throws JSONException {
        JSONArray array = new JSONArray();
        for (BookEntry book : books) {
            array.put(new JSONObject().put("name", book.name).put("path", book.path));
        }
        return array;
    }

    private static JSONArray catalogToJson(List<CwaClient.CwaBook> books) throws JSONException {
        JSONArray array = new JSONArray();
        if (books == null) {
            return array;
        }
        for (CwaClient.CwaBook book : books) {
            array.put(new JSONObject()
                    .put("title", book.title)
                    .put("author", book.author)
                    .put("href", book.href)
                    .put("cover", book.coverHref)
                    .put("updated", book.updated));
        }
        return array;
    }

    private static JSONArray progressToJson(List<ProgressEntry> entries) throws JSONException {
        JSONArray array = new JSONArray();
        if (entries == null) {
            return array;
        }
        for (ProgressEntry entry : entries) {
            array.put(new JSONObject()
                    .put("name", entry.name)
                    .put("path", entry.path)
                    .put("percent", entry.percent)
                    .put("finished", entry.finished));
        }
        return array;
    }

    private static JSONObject metaToJson(Map<String, CwaClient.MetaEntry> meta)
            throws JSONException {
        JSONObject object = new JSONObject();
        if (meta == null) {
            return object;
        }
        for (Map.Entry<String, CwaClient.MetaEntry> entry : meta.entrySet()) {
            CwaClient.MetaEntry value = entry.getValue();
            object.put(entry.getKey(), new JSONObject()
                    .put("title", value.title)
                    .put("authors", value.authors)
                    .put("series", value.series)
                    .put("pubdate", value.pubdate)
                    .put("series_index", value.seriesIndex)
                    .put("position", value.position == null ? JSONObject.NULL : value.position)
                    .put("position_raw",
                            value.positionRaw == null ? JSONObject.NULL : value.positionRaw));
        }
        return object;
    }

    private static JSONArray audiobooksToJson(List<AudiobookCatalog.Entry> entries)
            throws JSONException {
        JSONArray array = new JSONArray();
        if (entries == null) {
            return array;
        }
        for (AudiobookCatalog.Entry entry : entries) {
            JSONArray renders = new JSONArray();
            for (AudiobookCatalog.Render render : entry.renders) {
                renders.put(new JSONObject()
                        .put("id", render.id)
                        .put("current", render.current)
                        .put("voice", render.voice)
                        .put("engine", render.engine)
                        .put("duration", render.duration)
                        .put("units", render.units)
                        .put("bytes", render.bytes)
                        .put("published", render.published));
            }
            array.put(new JSONObject()
                    .put("slug", entry.slug)
                    .put("title", entry.title)
                    .put("author", entry.author)
                    .put("language", entry.language)
                    .put("voice", entry.voice)
                    .put("engine", entry.engine)
                    .put("duration", entry.duration)
                    .put("units", entry.units)
                    .put("bytes", entry.bytes)
                    .put("published", entry.published)
                    .put("render", entry.render)
                    .put("renders", renders));
        }
        return array;
    }

    private static List<BookEntry> booksFrom(JSONArray array) throws JSONException {
        List<BookEntry> books = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.getJSONObject(i);
            books.add(new BookEntry(item.optString("name"), item.optString("path")));
        }
        return books;
    }

    private static List<CwaClient.CwaBook> catalogFrom(JSONArray array) throws JSONException {
        List<CwaClient.CwaBook> books = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.getJSONObject(i);
            books.add(new CwaClient.CwaBook(
                    item.optString("title"),
                    item.optString("author"),
                    item.optString("href"),
                    item.optString("cover"),
                    item.optString("updated")));
        }
        return books;
    }

    private static List<ProgressEntry> progressFrom(JSONArray array) throws JSONException {
        List<ProgressEntry> entries = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.getJSONObject(i);
            entries.add(new ProgressEntry(
                    item.optString("name"),
                    item.optString("path"),
                    item.optInt("percent"),
                    item.optBoolean("finished")));
        }
        return entries;
    }

    private static Map<String, CwaClient.MetaEntry> metaFrom(JSONObject object)
            throws JSONException {
        Map<String, CwaClient.MetaEntry> meta = new java.util.HashMap<>();
        if (object == null) {
            return meta;
        }
        java.util.Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject item = object.getJSONObject(key);
            meta.put(key, new CwaClient.MetaEntry(
                    item.optString("title"),
                    item.optString("authors"),
                    item.optString("series"),
                    item.optString("pubdate"),
                    item.optDouble("series_index", 0),
                    item.isNull("position") ? null : item.optInt("position"),
                    item.isNull("position_raw") ? null : item.optDouble("position_raw")));
        }
        return meta;
    }

    private static List<AudiobookCatalog.Entry> audiobooksFrom(JSONArray array)
            throws JSONException {
        List<AudiobookCatalog.Entry> entries = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.getJSONObject(i);
            String slug = item.optString("slug");
            if (slug.isEmpty()) {
                continue;
            }
            List<AudiobookCatalog.Render> renders = new ArrayList<>();
            JSONArray renderArray = item.optJSONArray("renders");
            for (int j = 0; renderArray != null && j < renderArray.length(); j++) {
                JSONObject r = renderArray.optJSONObject(j);
                if (r == null) {
                    continue;
                }
                renders.add(new AudiobookCatalog.Render(
                        r.optString("id"),
                        r.optBoolean("current"),
                        r.optString("voice"),
                        r.optString("engine"),
                        r.optDouble("duration", 0),
                        r.optInt("units", 0),
                        r.optLong("bytes", 0),
                        r.optString("published")));
            }
            if (renders.isEmpty()) {
                // An entry with no render cannot be downloaded; keeping it
                // would only crash Entry.current().
                continue;
            }
            entries.add(new AudiobookCatalog.Entry(
                    slug,
                    item.optString("title"),
                    item.optString("author"),
                    item.optString("language"),
                    item.optString("voice"),
                    item.optString("engine"),
                    item.optDouble("duration", 0),
                    item.optInt("units", 0),
                    item.optLong("bytes", 0),
                    item.optString("published"),
                    item.optString("render"),
                    renders));
        }
        return entries;
    }

    // ----------------------------------------------------------- signature

    /**
     * Canonical text for the snapshot, sorted so feed order cannot change the
     * hash. Two fetches of the same library must produce the same signature,
     * otherwise every refresh would re-render and throw away the scroll
     * position.
     */
    private static String signature(State state) {
        StringBuilder out = new StringBuilder(2048);
        out.append("v").append(VERSION).append('\n');
        out.append("device:").append(state.deviceAnswered).append('\n');

        if (state.installed == null) {
            out.append("books:none\n");
        } else {
            List<BookEntry> sorted = new ArrayList<>(state.installed);
            sorted.sort(Comparator.comparing(book -> book.path));
            for (BookEntry book : sorted) {
                out.append("book\t").append(book.path).append('\t').append(book.name).append('\n');
            }
        }
        appendCatalog(out, "catalog", state.catalog);
        appendCatalog(out, "missing", state.missing);

        if (state.progress == null) {
            out.append("progress:none\n");
        } else {
            List<ProgressEntry> sorted = new ArrayList<>(state.progress);
            sorted.sort(Comparator.comparing(entry -> entry.path));
            for (ProgressEntry entry : sorted) {
                out.append("progress\t").append(entry.path).append('\t')
                        .append(entry.name).append('\t')
                        .append(entry.percent).append('\t')
                        .append(entry.finished).append('\n');
            }
        }

        if (state.meta != null) {
            List<String> keys = new ArrayList<>(state.meta.keySet());
            java.util.Collections.sort(keys);
            for (String key : keys) {
                CwaClient.MetaEntry value = state.meta.get(key);
                out.append("meta\t").append(key).append('\t')
                        .append(value.title).append('\t')
                        .append(value.authors).append('\t')
                        .append(value.series).append('\t')
                        .append(value.pubdate).append('\t')
                        .append(value.seriesIndex).append('\t')
                        .append(value.position).append('\t')
                        .append(value.positionRaw).append('\n');
            }
        }

        if (state.audiobooks == null) {
            out.append("audiobooks:none\n");
        } else {
            List<AudiobookCatalog.Entry> sorted = new ArrayList<>(state.audiobooks);
            sorted.sort(Comparator.comparing((AudiobookCatalog.Entry entry) -> entry.slug)
                    .thenComparing(entry -> entry.render)
                    .thenComparing(entry -> entry.title));
            for (AudiobookCatalog.Entry entry : sorted) {
                out.append("audiobook\t")
                        .append(entry.slug).append('\t')
                        .append(entry.title).append('\t')
                        .append(entry.author).append('\t')
                        .append(entry.language).append('\t')
                        .append(entry.voice).append('\t')
                        .append(entry.engine).append('\t')
                        .append(entry.duration).append('\t')
                        .append(entry.units).append('\t')
                        .append(entry.bytes).append('\t')
                        .append(entry.published).append('\t')
                        .append(entry.render).append('\n');
                List<AudiobookCatalog.Render> renders = new ArrayList<>(entry.renders);
                renders.sort(Comparator.comparing(render -> render.id));
                for (AudiobookCatalog.Render render : renders) {
                    out.append("render\t")
                            .append(entry.slug).append('\t')
                            .append(render.id).append('\t')
                            .append(render.current).append('\t')
                            .append(render.voice).append('\t')
                            .append(render.engine).append('\t')
                            .append(render.duration).append('\t')
                            .append(render.units).append('\t')
                            .append(render.bytes).append('\t')
                            .append(render.published).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static void appendCatalog(StringBuilder out, String name,
                                      List<CwaClient.CwaBook> books) {
        if (books == null) {
            out.append(name).append(":none\n");
            return;
        }
        List<CwaClient.CwaBook> sorted = new ArrayList<>(books);
        sorted.sort(Comparator.comparing((CwaClient.CwaBook book) -> book.href)
                .thenComparing(book -> book.title));
        for (CwaClient.CwaBook book : sorted) {
            out.append(name).append('\t')
                    .append(book.href).append('\t')
                    .append(book.title).append('\t')
                    .append(book.author).append('\t')
                    .append(book.coverHref).append('\t')
                    .append(book.updated).append('\n');
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            // Every Android build ships SHA-256; this is only a fallback for a
            // broken provider, and a stable string still works as a key.
            return Integer.toHexString(value.hashCode());
        }
    }
}
