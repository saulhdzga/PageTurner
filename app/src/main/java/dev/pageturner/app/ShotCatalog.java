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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Screenshots the Kindle has shared with the lab.
 *
 * <p>This is deliberately separate from {@link AudiobookCatalog}: the two
 * features share a host but not a lifecycle, an index shape or an auth story.
 * Screenshots live under {@code /shots}, which is <em>not</em> behind
 * Cloudflare Access — the Kindle plugin has no Access credentials, so writes
 * there use a shared token and reads are public. That means no service-token
 * headers here, and it is the one place in the app where that is correct.
 *
 * <p>Nothing touches the UI: callers run this on a worker thread. Downloads
 * stream to a {@code .part} file and only rename into place once complete.
 */
public final class ShotCatalog {

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int BUFFER = 32 * 1024;

    private static final String INDEX = "/shots/index.json";

    /**
     * The same rule as the lab receiver and the plugin: one path segment, a
     * .png extension, the shared character set. An index is external input, so
     * a malformed name must never become a file name or a URL path.
     */
    private static final Pattern SAFE_NAME =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._ ()\\-]{0,179}\\.png");

    private ShotCatalog() {
    }

    /** One screenshot, as listed by the lab's index. */
    public static final class Entry {
        public final String name;
        public final long bytes;
        /** Lab-local timestamp, {@code yyyy-MM-ddTHH:mm:ss}. */
        public final String at;

        Entry(String name, long bytes, String at) {
            this.name = name;
            this.bytes = bytes;
            this.at = at == null ? "" : at;
        }

        /** Human size, rounded up so a small screenshot never reads as 0. */
        public String sizeLabel() {
            if (bytes <= 0) {
                return "unknown size";
            }
            if (bytes < 1024) {
                return bytes + " B";
            }
            if (bytes < 1024 * 1024) {
                return Math.max(1, Math.round(bytes / 1024.0)) + " KB";
            }
            return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }

        /** "2026-11-02 21:42" — the seconds do not help identify a screenshot. */
        public String timeLabel() {
            if (at.length() >= 16) {
                return at.substring(0, 16).replace('T', ' ');
            }
            return at;
        }
    }

    /**
     * Lists the screenshots the lab has received, newest first.
     *
     * @param baseUrl public CWA address, e.g. {@code https://books.example.dev}
     * @throws IOException when the host is unreachable or the index is unreadable
     */
    public static List<Entry> fetch(String baseUrl) throws IOException {
        String url = CwaClient.normalizeBase(baseUrl) + INDEX;
        HttpURLConnection connection = open(url);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("screenshot index HTTP " + code);
            }
            String body;
            try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                body = new String(readAll(in), StandardCharsets.UTF_8);
            }
            List<Entry> out = new ArrayList<>();
            JSONArray shots = new JSONObject(body).optJSONArray("shots");
            for (int i = 0; shots != null && i < shots.length(); i++) {
                JSONObject shot = shots.optJSONObject(i);
                if (shot == null) {
                    continue;
                }
                String name = shot.optString("name", "");
                if (!SAFE_NAME.matcher(name).matches()) {
                    continue;
                }
                out.add(new Entry(name, shot.optLong("bytes", 0), shot.optString("at")));
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("unparsable screenshot index: " + e.getMessage(), e);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Downloads one screenshot into {@code destDir}.
     *
     * @return the complete file, ready to hand to an image viewer
     * @throws IOException on a bad name, an HTTP error, or a failed write
     */
    public static File download(String baseUrl, String name, File destDir)
            throws IOException {
        if (name == null || !SAFE_NAME.matcher(name).matches()) {
            throw new IOException("bad screenshot name: " + name);
        }
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir.getAbsolutePath());
        }
        File target = new File(destDir, name);
        File part = new File(destDir, name + ".part");
        // KOReader screenshot names contain spaces ("Screenshot_book_p12_…"),
        // which are legal in a name but not raw in a URL path.
        String encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        String url = CwaClient.normalizeBase(baseUrl) + "/shots/" + encoded;
        HttpURLConnection connection = open(url);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("screenshot HTTP " + code);
            }
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(part))) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
            if (!part.renameTo(target)) {
                throw new IOException("could not move " + name + " into place");
            }
            return target;
        } finally {
            if (part.exists()) {
                part.delete();
            }
            connection.disconnect();
        }
    }

    /**
     * No Access headers on purpose: this route is public for reads. See the
     * class comment and {@code ops/shots/README.md} for the tradeoff.
     */
    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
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
