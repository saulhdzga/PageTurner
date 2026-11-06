package dev.pageturner.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The audiobooks the lab has published, and the downloader for them.
 *
 * <p>The lab writes a single {@code index.json} next to the per-book folders,
 * so the phone never has to guess a URL or probe for files. The whole tree sits
 * behind Cloudflare Access on the same public host as CWA, which is why the
 * two service-token headers are sent on every request instead of a login.
 *
 * <p>Nothing here touches the UI: callers run it on a worker thread and post
 * the results themselves. The download streams to {@code .part} files and only
 * renames them into place once complete, so a killed transfer can never leave a
 * truncated file under a name the player trusts.
 */
public final class AudiobookCatalog {

    private static final int CONNECT_TIMEOUT_MS = 15000;
    /** Audio is large and the phone may be on a weak link; a slow read is fine. */
    private static final int READ_TIMEOUT_MS = 60000;
    private static final int BUFFER = 64 * 1024;

    private static final String INDEX = "/ingest/audiobooks/index.json";
    private static final String AUDIO = "audio.m4b";
    private static final String ALIGNMENT = "alignment.json";

    /**
     * The slug becomes both a URL path segment and a directory name. Restricting
     * it here means a malformed index cannot make the app write outside the
     * audiobooks folder.
     */
    private static final Pattern SAFE_SLUG = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private AudiobookCatalog() {
    }

    /** Byte progress of one download. Called on the worker thread, once per chunk. */
    public interface ProgressListener {
        /**
         * @param done  bytes written so far
         * @param total expected size, or 0 when the server sent no Content-Length
         */
        void onProgress(long done, long total);
    }

    /** One published audiobook, as listed by the lab's index. */
    public static final class Entry {
        public final String slug;
        public final String title;
        public final String author;
        public final String language;
        public final String voice;
        public final String engine;
        /** Narrated length in seconds. */
        public final double duration;
        /** Sentence units, i.e. the granularity of the read-along sync. */
        public final int units;
        public final long bytes;
        public final String published;

        Entry(String slug, String title, String author, String language, String voice,
              String engine, double duration, int units, long bytes, String published) {
            this.slug = slug;
            this.title = title == null ? "" : title;
            this.author = author == null ? "" : author;
            this.language = language == null ? "" : language;
            this.voice = voice == null ? "" : voice;
            this.engine = engine == null ? "" : engine;
            this.duration = duration;
            this.units = units;
            this.bytes = bytes;
            this.published = published == null ? "" : published;
        }

        /**
         * Size in decimal megabytes, matching what {@code publish.py} prints.
         * Rounded up so a small book never reads as "Download (0 MB)".
         */
        public long megabytes() {
            return bytes <= 0 ? 0 : Math.max(1, Math.round(bytes / 1_000_000.0));
        }

        @Override
        public String toString() {
            return author.isEmpty() ? title : title + " — " + author;
        }
    }

    /**
     * Lists what the lab has published.
     *
     * @param baseUrl public CWA address, e.g. {@code https://books.example.dev}
     * @throws IOException when the catalog is unreachable or unreadable
     */
    public static List<Entry> fetch(String baseUrl, String cfId, String cfSecret)
            throws IOException {
        String url = CwaClient.normalizeBase(baseUrl) + INDEX;
        HttpURLConnection connection = open(url, cfId, cfSecret);
        try {
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_FORBIDDEN) {
                throw new IOException("audiobook catalog rejected the Access token (403)");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("audiobook catalog HTTP " + code);
            }
            String body;
            try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                body = new String(readAll(in), StandardCharsets.UTF_8);
            }
            List<Entry> out = new ArrayList<>();
            JSONArray books = new JSONObject(body).optJSONArray("books");
            for (int i = 0; books != null && i < books.length(); i++) {
                JSONObject b = books.optJSONObject(i);
                if (b == null) {
                    continue;
                }
                String slug = b.optString("slug", "");
                if (slug.isEmpty()) {
                    // Without a slug the book cannot be addressed at all.
                    continue;
                }
                out.add(new Entry(
                        slug,
                        b.optString("title"),
                        b.optString("author"),
                        b.optString("language"),
                        b.optString("voice"),
                        b.optString("engine"),
                        b.optDouble("duration", 0),
                        b.optInt("units", 0),
                        b.optLong("bytes", 0),
                        b.optString("published")));
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("unparsable audiobook catalog: " + e.getMessage(), e);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Downloads both artefacts of one book into {@code destDir}, leaving it in
     * the layout the player expects: {@code audio.m4b} and {@code alignment.json}.
     *
     * <p>The audio goes first and the alignment last. The app treats the folder
     * as a local audiobook when {@code alignment.json} is present, so writing it
     * at the very end means a download interrupted between the two files can
     * never masquerade as a complete one.
     *
     * @param listener progress sink, called on the caller's thread; may be null
     * @throws IOException on any failure, with the HTTP code when there is one
     */
    public static void download(String baseUrl, String cfId, String cfSecret, String slug,
                                File destDir, ProgressListener listener) throws IOException {
        if (slug == null || !SAFE_SLUG.matcher(slug).matches()) {
            throw new IOException("bad audiobook slug: " + slug);
        }
        String root = CwaClient.normalizeBase(baseUrl) + "/ingest/audiobooks/" + slug + "/";
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir.getAbsolutePath());
        }

        File audio = new File(destDir, AUDIO);
        long total = transfer(root + AUDIO, audio, cfId, cfSecret, listener);

        // The audio is the whole transfer for practical purposes; alignment.json
        // is a fraction of a percent of it. Finishing the bar here keeps it from
        // stepping backwards when the second file starts.
        if (listener != null) {
            listener.onProgress(audio.length(), total < 0 ? 0 : total);
        }
        transfer(root + ALIGNMENT, new File(destDir, ALIGNMENT), cfId, cfSecret, null);
    }

    /**
     * Streams one URL into {@code target + ".part"} and renames it into place.
     *
     * @return the announced Content-Length, or -1 when the server sent none
     */
    private static long transfer(String url, File target, String cfId, String cfSecret,
                                 ProgressListener listener) throws IOException {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        HttpURLConnection connection = open(url, cfId, cfSecret);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException(target.getName() + " HTTP " + code);
            }
            long length = connection.getContentLengthLong();
            long total = length < 0 ? 0 : length;
            if (listener != null) {
                listener.onProgress(0, total);
            }
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(part))) {
                byte[] buffer = new byte[BUFFER];
                long done = 0;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    done += read;
                    if (listener != null) {
                        listener.onProgress(done, total);
                    }
                }
            }
            if (!part.renameTo(target)) {
                throw new IOException("could not move " + target.getName() + " into place");
            }
            return length;
        } finally {
            // Also runs after a successful rename, where the part is gone.
            if (part.exists()) {
                part.delete();
            }
            connection.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String clientId, String secret)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("CF-Access-Client-Id", clientId == null ? "" : clientId);
        connection.setRequestProperty("CF-Access-Client-Secret", secret == null ? "" : secret);
        return connection;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
