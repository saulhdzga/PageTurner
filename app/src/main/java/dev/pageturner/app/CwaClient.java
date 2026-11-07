package dev.pageturner.app;

import android.util.Base64;
import android.util.Xml;

import dev.pageturner.core.OpdsLinks;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the Calibre-Web-Automated OPDS catalogue.
 *
 * <p>OPDS is Atom XML, but the root feed is a <em>navigation</em> feed: its
 * entries are categories ("By Newest", "By Author", …), not books. Treating
 * those as books yields a handful of entries with no covers, which looks like a
 * broken parser rather than a wrong assumption.
 *
 * <p>So the client follows the navigation to an all-books feed and then walks
 * its {@code rel="next"} links. A 76-book library is several pages.
 */
public final class CwaClient {

    private static final int TIMEOUT_MS = 15000;
    private static final int MAX_PAGES = 20;
    private static final int MAX_NAV_DEPTH = 5;

    /**
     * When set, every fetched feed is written here as feed_N.xml. Temporary
     * diagnostic: OPDS feed shapes differ between Calibre-Web versions, and
     * guessing at them is how the parser gets written wrong.
     */
    static java.io.File debugDir;
    private static int debugCounter;

    private static final String ACQUISITION_REL = "http://opds-spec.org/acquisition";
    private static final String THUMBNAIL_REL = "http://opds-spec.org/image/thumbnail";
    private static final String IMAGE_REL = "http://opds-spec.org/image";
    private static final String COVER_REL = "http://opds-spec.org/cover";
    private static final String SUBSECTION_REL = "subsection";
    private static final String SUBSECTION_URL_REL = "http://opds-spec.org/subsection";
    private static final String CRAWLABLE_REL = "http://opds-spec.org/crawlable";

    private CwaClient() {
    }

    /** One catalogue entry. */
    public static final class CwaBook {
        public final String title;
        public final String author;
        public final String href;
        /** Cover image URL, or "" when the catalogue did not offer one. */
        public final String coverHref;
        /** ISO-8601 <updated> value; sorts correctly as a plain string. */
        public final String updated;

        CwaBook(String title, String author, String href, String coverHref) {
            this(title, author, href, coverHref, "");
        }

        CwaBook(String title, String author, String href, String coverHref, String updated) {
            this.title = title == null ? "" : title;
            this.author = author == null ? "" : author;
            this.href = href == null ? "" : href;
            this.coverHref = coverHref == null ? "" : coverHref;
            this.updated = updated == null ? "" : updated;
        }

        @Override
        public String toString() {
            return author.isEmpty() ? title : title + " — " + author;
        }
    }

    /** Series and publication data, which OPDS does not expose. */
    public static final class MetaEntry {
        public final String title;
        public final String authors;
        public final String series;
        public final String pubdate;
        public final double seriesIndex;
        /** KOSync position in percent; null when CWA has no synced position. */
        public final Integer position;
        /** Raw stored value, which is not consistently scaled. */
        public final Double positionRaw;

        MetaEntry(String title, String authors, String series, String pubdate,
                  double seriesIndex, Integer position, Double positionRaw) {
            this.title = title == null ? "" : title;
            this.authors = authors == null ? "" : authors;
            this.series = series == null ? "" : series;
            this.pubdate = pubdate == null ? "" : pubdate;
            this.seriesIndex = seriesIndex;
            this.position = position;
            this.positionRaw = positionRaw;
        }
    }

    /**
     * Series and publication dates from CWA's own database, via the ingest
     * service. Authenticated with the same Access service token as uploads.
     */
    public static List<MetaEntry> fetchMeta(String baseUrl, String clientId, String secret)
            throws IOException {
        String url = normalizeBase(baseUrl) + "/ingest/meta";
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("CF-Access-Client-Id", clientId);
        connection.setRequestProperty("CF-Access-Client-Secret", secret);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("meta HTTP " + code);
            }
            String body;
            try (InputStream in = connection.getInputStream()) {
                body = new String(readAll(in), StandardCharsets.UTF_8);
            }
            List<MetaEntry> out = new ArrayList<>();
            JSONArray books = new JSONObject(body).optJSONArray("books");
            for (int i = 0; books != null && i < books.length(); i++) {
                JSONObject b = books.getJSONObject(i);
                out.add(new MetaEntry(
                        b.optString("title"),
                        b.optString("authors"),
                        b.optString("series"),
                        b.optString("pubdate"),
                        b.optDouble("series_index", 0),
                        b.isNull("position") ? null : b.optInt("position"),
                        b.isNull("position_raw") ? null : b.optDouble("position_raw")));
            }
            return out;
        } catch (org.json.JSONException e) {
            throw new IOException("unparsable meta", e);
        } finally {
            connection.disconnect();
        }
    }

    /** Base URL without the OPDS suffix, for non-OPDS endpoints. */
    public static String normalizeBase(String baseUrl) throws IOException {
        String url = normalizeCatalogUrl(baseUrl);
        return url.endsWith("/opds") ? url.substring(0, url.length() - 5) : url;
    }

    /** One feed, undecided: either books or further navigation. */
    public static final class Node {
        public final List<CwaBook> books;
        public final List<CwaBook> subsections;

        Node(List<CwaBook> books, List<CwaBook> subsections) {
            this.books = books;
            this.subsections = subsections;
        }
    }

    /**
     * Fetches one feed without deciding what it is. Author and series indexes
     * are navigation feeds whose entries are letter buckets, so a caller that
     * wants names has to drill, not descend blindly.
     */
    public static Node fetchNode(String url, String user, String password) throws IOException {
        Feed feed = fetchFeed(url, user, password);
        return new Node(feed.books, feed.subsections);
    }

    /** A parsed feed: its books, its navigation links, and its next page. */
    static final class Feed {
        final List<CwaBook> books = new ArrayList<>();
        final List<CwaBook> subsections = new ArrayList<>();
        String next;
    }

    /**
     * Fetches the whole catalogue, following navigation and pagination.
     *
     * @param baseUrl e.g. {@code https://books.example.dev}
     */
    public static List<CwaBook> fetchCatalog(String baseUrl, String user, String password)
            throws IOException {
        return collectBooks(fetchFeed(normalizeCatalogUrl(baseUrl), user, password),
                user, password);
    }

    /**
     * Shelves, including magic shelves.
     *
     * <p>Magic shelves are where CWA keeps its own read/unread views, so this is
     * also how the catalogue's read state becomes visible to the app.
     */
    public static List<CwaBook> fetchShelves(String baseUrl, String user, String password)
            throws IOException {
        String base = normalizeCatalogUrl(baseUrl);
        List<CwaBook> shelves = new ArrayList<>(
                fetchFeed(base + "/shelfindex", user, password).subsections);
        try {
            shelves.addAll(fetchFeed(base + "/magicshelfindex", user, password).subsections);
        } catch (IOException ignored) {
            // No magic shelves is not an error.
        }
        return shelves;
    }

    /**
     * A navigation feed such as {@code /opds/author} or {@code /opds/series}.
     * Each entry is a subsection the caller can open with {@link #fetchBooks}.
     */
    public static List<CwaBook> fetchNavigation(String baseUrl, String section,
                                                String user, String password)
            throws IOException {
        String url = normalizeCatalogUrl(baseUrl) + "/" + section;
        return fetchFeed(url, user, password).subsections;
    }

    /** Books on an arbitrary feed, descending navigation and following pages. */
    public static List<CwaBook> fetchBooks(String url, String user, String password)
            throws IOException {
        return collectBooks(fetchFeed(url, user, password), user, password);
    }

    private static List<CwaBook> collectBooks(Feed feed, String user, String password)
            throws IOException {
        // Calibre-Web nests navigation: /opds -> /opds/books -> /opds/books/letter/00
        // -> actual books. Descend until a feed yields books, bounded so a
        // mis-shaped catalogue cannot loop.
        int depth = 0;
        while (feed.books.isEmpty() && !feed.subsections.isEmpty() && depth < MAX_NAV_DEPTH) {
            feed = fetchFeed(pickSubsection(feed.subsections), user, password);
            depth++;
        }

        List<CwaBook> books = new ArrayList<>(feed.books);
        String next = feed.next;
        int pages = 1;
        while (next != null && pages < MAX_PAGES) {
            Feed page = fetchFeed(next, user, password);
            if (page.books.isEmpty()) {
                break;
            }
            books.addAll(page.books);
            next = page.next;
            pages++;
        }
        return books;
    }

    /**
     * Picks the branch that leads to the whole catalogue: the alphabetical
     * book list, then the "All" letter bucket, then anything offered.
     */
    private static String pickSubsection(List<CwaBook> subsections) {
        for (CwaBook nav : subsections) {
            if (nav.href.endsWith("/books")) {
                return nav.href;
            }
        }
        for (CwaBook nav : subsections) {
            if ("all".equalsIgnoreCase(nav.title.trim())) {
                return nav.href;
            }
        }
        for (CwaBook nav : subsections) {
            if (nav.href.contains("/letter/00")) {
                return nav.href;
            }
        }
        return subsections.get(0).href;
    }

    // ---------------------------------------------------------------- http

    private static Feed fetchFeed(String url, String user, String password) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("Accept", "application/atom+xml");
        if (user != null && !user.isEmpty()) {
            String token = user + ":" + (password == null ? "" : password);
            String encoded = Base64.encodeToString(
                    token.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            connection.setRequestProperty("Authorization", "Basic " + encoded);
        }
        try {
            int code = connection.getResponseCode();
            if (code == 401) {
                throw new IOException("CWA rejected the credentials (401)");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("CWA returned HTTP " + code + " for " + url);
            }
            try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                byte[] body = readAll(in);
                dump(body);
                return parse(new java.io.ByteArrayInputStream(body), url);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(64 * 1024);
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void dump(byte[] body) {
        if (debugDir == null) {
            return;
        }
        try {
            if (!debugDir.exists()) {
                debugDir.mkdirs();
            }
            java.io.File file = new java.io.File(debugDir, "feed_" + (debugCounter++) + ".xml");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(body);
            }
        } catch (IOException ignored) {
            // Diagnostics must never break the feature.
        }
    }

    /** Accepts a bare host, a host with a path, or the catalogue URL itself. */
    static String normalizeCatalogUrl(String baseUrl) throws IOException {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IOException("no CWA address configured");
        }
        String url = baseUrl.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (!url.endsWith("/opds")) {
            url = url + "/opds";
        }
        return url;
    }

    // --------------------------------------------------------------- parse

    static Feed parse(InputStream in, String baseUrl) throws IOException {
        Feed feed = new Feed();
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            parser.setInput(in, null);

            String title = null;
            String author = null;
            String href = null;
            // Best acquisition link seen so far for this entry. One entry can
            // carry a link per format, so href is the best-ranked one, not the
            // last one parsed.
            int hrefRank = OpdsLinks.NOT_READABLE;
            String cover = null;
            String subsection = null;
            String updated = null;
            boolean inEntry = false;
            boolean inAuthor = false;

            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                String name = parser.getName();
                switch (event) {
                    case XmlPullParser.START_TAG:
                        if ("entry".equals(name)) {
                            inEntry = true;
                            title = null;
                            author = null;
                            href = null;
                            hrefRank = OpdsLinks.NOT_READABLE;
                            cover = null;
                            subsection = null;
                            updated = null;
                        } else if (inEntry && "updated".equals(name)) {
                            updated = parser.nextText();
                        } else if (inEntry && "title".equals(name)) {
                            title = parser.nextText();
                        } else if (inEntry && "author".equals(name)) {
                            inAuthor = true;
                        } else if (inEntry && inAuthor && "name".equals(name)) {
                            author = parser.nextText();
                        } else if (inEntry && "link".equals(name)) {
                            String rel = parser.getAttributeValue(null, "rel");
                            String type = parser.getAttributeValue(null, "type");
                            String linkHref = parser.getAttributeValue(null, "href");
                            if (linkHref == null) {
                                break;
                            }
                            // Calibre-Web classifies links by type far more
                            // than by rel: navigation entries carry
                            // type="...profile=opds-catalog" and NO rel at all,
                            // while books carry an epub/pdf MIME type.
                            boolean isAcquisition =
                                    (rel != null && rel.startsWith(ACQUISITION_REL))
                                    || (type != null
                                        && (type.contains("epub")
                                            || type.contains("pdf")
                                            || type.contains("acquisition")));
                            boolean isNavigation =
                                    SUBSECTION_REL.equals(rel)
                                    || SUBSECTION_URL_REL.equals(rel)
                                    || CRAWLABLE_REL.equals(rel)
                                    || (rel == null && type != null
                                        && type.contains("opds-catalog"));

                            if (isAcquisition) {
                                // Calibre-Web emits one acquisition link per
                                // format (EPUB, PDF, M4B, ...) inside one entry.
                                // Keep the most readable one instead of letting
                                // the last link — often the audiobook — win.
                                int rank = OpdsLinks.rank(type);
                                if (rank > hrefRank) {
                                    href = absolute(linkHref, baseUrl);
                                    hrefRank = rank;
                                }
                            } else if (isNavigation) {
                                subsection = absolute(linkHref, baseUrl);
                            } else if (THUMBNAIL_REL.equals(rel) || IMAGE_REL.equals(rel)
                                    || COVER_REL.equals(rel)) {
                                if (cover == null || THUMBNAIL_REL.equals(rel)) {
                                    cover = absolute(linkHref, baseUrl);
                                }
                            }
                        }
                        break;
                    case XmlPullParser.END_TAG:
                        if ("author".equals(name)) {
                            inAuthor = false;
                        } else if ("entry".equals(name)) {
                            inEntry = false;
                            if (title != null && !title.isEmpty()) {
                                if (href != null) {
                                    feed.books.add(
                                            new CwaBook(title, author, href, cover, updated));
                                } else if (subsection != null) {
                                    feed.subsections.add(
                                            new CwaBook(title, author, subsection, cover, updated));
                                }
                            }
                        }
                        break;
                    case XmlPullParser.START_DOCUMENT:
                    case XmlPullParser.END_DOCUMENT:
                        break;
                    default:
                        break;
                }
                // Pagination lives on a feed-level link, outside any entry.
                if (event == XmlPullParser.START_TAG && "link".equals(name) && !inEntry) {
                    String rel = parser.getAttributeValue(null, "rel");
                    String linkHref = parser.getAttributeValue(null, "href");
                    if ("next".equals(rel) && linkHref != null) {
                        feed.next = absolute(linkHref, baseUrl);
                    }
                }
                event = parser.next();
            }
        } catch (Exception e) {
            throw new IOException("could not parse OPDS: " + e.getMessage(), e);
        }
        return feed;
    }

    private static String absolute(String href, String baseUrl) {
        if (href.startsWith("http://") || href.startsWith("https://")) {
            return href;
        }
        String base = baseUrl;
        int opds = base.indexOf("/opds");
        if (opds > 0) {
            base = base.substring(0, opds);
        }
        return href.startsWith("/") ? base + href : base + "/" + href;
    }
}
