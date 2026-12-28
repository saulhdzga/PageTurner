package dev.pageturner.app;

import android.util.Base64;
import android.util.Xml;

import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.pageturner.core.SeriesTitle;

/**
 * Reads the BookOrbit catalogue and the reading progress it owns.
 *
 * <p>BookOrbit is not a library manager: it exposes a read-only OPDS view of a
 * Calibre tree that CWA still owns. Since the progress authority moved away
 * from CWA's KOSync state, the app needs two entry points here — the OPDS feed
 * ({@code /api/v1/opds}) and the KOReader progress API
 * ({@code /api/v1/koreader}).
 *
 * <p>Two credential systems, not one: OPDS accounts are HTTP Basic, the
 * KOReader endpoint takes an API key in a header. Do not mix them.
 */
public final class BookOrbitClient {

    private static final int TIMEOUT_MS = 15000;

    /** The progress endpoint rejected the API key; callers surface this loudly. */
    public static final class AuthException extends IOException {
        AuthException(String message) {
            super(message);
        }
    }

    /**
     * BookOrbit paginates at 50 entries per page. Twenty pages caps the walk at
     * a thousand entries, matching {@code CwaClient}'s bound so a mis-shaped
     * catalogue cannot loop forever.
     */
    private static final int MAX_PAGES = 20;

    private static final String OPDS_PATH = "/api/v1/opds";
    private static final String KOREADER_PATH = "/api/v1/koreader";

    private static final String SUBSECTION_REL = "subsection";
    private static final String IMAGE_REL = "http://opds-spec.org/image";
    private static final String SERIES_REL = "http://opds-spec.org/sort/series";

    /** Entry ids are {@code urn:bookorbit:book:<n>}; the number is the API's book id. */
    private static final Pattern BOOK_ID = Pattern.compile("^urn:bookorbit:book:(\\d+)$");

    private BookOrbitClient() {
    }

    /** One OPDS book entry. */
    public static final class Book {
        public final int bookId;
        public final String title;
        public final String author;
        /** Series name, or "" when the entry carries no series link. */
        public final String series;
        /** Position inside the series; null when BookOrbit did not publish one. */
        public final Double seriesIndex;
        /** ISO-8601 <updated> value; sorts correctly as a plain string. */
        public final String updated;
        /** Cover image URL, or "" when the entry offered none. */
        public final String coverHref;
        /** EPUB download URL, or "" when the entry offered no EPUB. */
        public final String acquisitionHref;
        /** Short format token for the acquisition link, or "" when there is none. */
        public final String format;

        Book(int bookId, String title, String author, String series, Double seriesIndex,
             String updated, String coverHref, String acquisitionHref, String format) {
            this.bookId = bookId;
            this.title = title == null ? "" : title;
            this.author = author == null ? "" : author;
            this.series = series == null ? "" : series;
            this.seriesIndex = seriesIndex;
            this.updated = updated == null ? "" : updated;
            this.coverHref = coverHref == null ? "" : coverHref;
            this.acquisitionHref = acquisitionHref == null ? "" : acquisitionHref;
            this.format = format == null ? "" : format;
        }

        @Override
        public String toString() {
            return author.isEmpty() ? title : title + " — " + author;
        }
    }

    // ------------------------------------------------------------- catalog

    /**
     * Fetches the whole "All Books" catalogue.
     *
     * @param baseUrl either the host ({@code https://books.example.dev}) or the
     *     OPDS root itself ({@code https://books.example.dev/api/v1/opds})
     */
    public static List<Book> fetchCatalog(String baseUrl, String user, String pass)
            throws IOException {
        String origin = normalizeOrigin(baseUrl);
        Feed root = fetchFeed(origin + OPDS_PATH, origin, user, pass);

        // The OPDS root is a navigation feed: its entries are sections (All
        // Books, Recent, Authors, …), not books. Descend into "All Books" by
        // the link shape BookOrbit uses; fall back to the first section so a
        // renamed feed still works instead of returning nothing.
        String booksUrl = pickCatalogUrl(root);
        Feed feed = booksUrl == null ? root : fetchFeed(booksUrl, origin, user, pass);

        // Pagination is a feed-level rel="next". There is no "total pages"
        // field to pre-compute, so this walks links until one is missing.
        List<Book> books = new ArrayList<>(feed.books);
        String next = feed.next;
        int pages = 1;
        while (next != null && pages < MAX_PAGES) {
            Feed page = fetchFeed(next, origin, user, pass);
            books.addAll(page.books);
            next = page.next;
            pages++;
        }
        return books;
    }

    /**
     * Prefers the section whose href ends with {@code /catalog}, then the one
     * titled "All Books", then whatever comes first. Returns null when the root
     * feed lists books directly, which keeps that shape working too.
     */
    private static String pickCatalogUrl(Feed feed) {
        if (feed.sections.isEmpty()) {
            return null;
        }
        for (Nav nav : feed.sections) {
            if (endsWithPath(nav.href, "/catalog") && isAllBooks(nav.title)) {
                return nav.href;
            }
        }
        for (Nav nav : feed.sections) {
            if (endsWithPath(nav.href, "/catalog")) {
                return nav.href;
            }
        }
        for (Nav nav : feed.sections) {
            if (isAllBooks(nav.title)) {
                return nav.href;
            }
        }
        return feed.sections.get(0).href;
    }

    private static boolean isAllBooks(String title) {
        return title != null && "all books".equals(title.trim().toLowerCase(Locale.ROOT));
    }

    /** Compares the path of an href, ignoring any query string. */
    private static boolean endsWithPath(String href, String suffix) {
        String path = href;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.endsWith(suffix);
    }

    // ------------------------------------------------------------ progress

    /**
     * Reads BookOrbit's stored KOReader position for one book.
     *
     * @return the percentage in 0..100, or null when BookOrbit has no position
     *     for the book (the endpoint answers {@code null}) or the payload does
     *     not carry the field
     */
    public static Double fetchProgress(String baseUrl, String apiKey, int bookId)
            throws IOException {
        String url = normalizeOrigin(baseUrl) + KOREADER_PATH + "/books/" + bookId + "/progress";
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("Accept", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) {
            connection.setRequestProperty("X-Api-Key", apiKey);
        }
        try {
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED
                    || code == HttpURLConnection.HTTP_FORBIDDEN) {
                throw new AuthException("BookOrbit rejected the API key (HTTP " + code + ")");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("BookOrbit returned HTTP " + code + " for " + url);
            }
            String body;
            try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                body = new String(readAll(in), StandardCharsets.UTF_8);
            }
            return parsePercentage(body);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * A 200 with an unexpected body is not a failure: the app can live without
     * a synced position, so this returns null instead of throwing.
     */
    static Double parsePercentage(String body) {
        if (body == null) {
            return null;
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty() || "null".equals(trimmed)) {
            return null;
        }
        try {
            Object value = new JSONObject(trimmed).opt("canonicalPercentage");
            if (value == null || value == JSONObject.NULL) {
                return null;
            }
            if (value instanceof Number) {
                return Double.valueOf(((Number) value).doubleValue());
            }
            if (value instanceof String) {
                String text = ((String) value).trim();
                if (text.isEmpty() || "null".equals(text)) {
                    return null;
                }
                return Double.valueOf(text);
            }
            return null;
        } catch (Exception e) {
            // A 200 without the expected scalar is not fatal: no position fits.
            return null;
        }
    }

    // ----------------------------------------------------------------- http

    private static Feed fetchFeed(String url, String origin, String user, String password)
            throws IOException {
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
                throw new IOException("BookOrbit rejected the OPDS credentials (401) for " + url);
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("BookOrbit returned HTTP " + code + " for " + url);
            }
            try (InputStream in = new BufferedInputStream(connection.getInputStream())) {
                return parse(new ByteArrayInputStream(readAll(in)), origin);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- parse

    /** A parsed feed: its books, its navigation sections, and its next page. */
    private static final class Feed {
        final List<Book> books = new ArrayList<>();
        final List<Nav> sections = new ArrayList<>();
        String next;
    }

    /** One navigation entry of the OPDS root. */
    private static final class Nav {
        final String title;
        final String href;

        Nav(String title, String href) {
            this.title = title == null ? "" : title;
            this.href = href;
        }
    }

    private static Feed parse(InputStream in, String origin) throws IOException {
        Feed feed = new Feed();
        try {
            XmlPullParser parser = Xml.newPullParser();
            // Namespaces are off, like CwaClient: the feed uses dc:/opds:
            // prefixes, and the elements this client needs are unprefixed or
            // carry their meaning in link attributes anyway.
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            parser.setInput(in, null);

            String id = null;
            String title = null;
            String author = null;
            String updated = null;
            String cover = null;
            String acquisition = null;
            String format = null;
            String seriesTitle = null;
            String sectionHref = null;
            boolean inEntry = false;
            boolean inAuthor = false;

            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                String name = parser.getName();
                switch (event) {
                    case XmlPullParser.START_TAG:
                        if ("entry".equals(name)) {
                            inEntry = true;
                            id = null;
                            title = null;
                            author = null;
                            updated = null;
                            cover = null;
                            acquisition = null;
                            format = null;
                            seriesTitle = null;
                            sectionHref = null;
                        } else if (inEntry && "id".equals(name)) {
                            id = parser.nextText();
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
                            String linkTitle = parser.getAttributeValue(null, "title");
                            if (linkHref == null) {
                                break;
                            }
                            if (rel != null && rel.contains("acquisition")
                                    && type != null
                                    && type.toLowerCase(Locale.ROOT).contains("epub")) {
                                // One link per format; only EPUB is readable in
                                // this app, so later formats never override it.
                                if (acquisition == null) {
                                    acquisition = absolute(linkHref, origin);
                                    format = "EPUB";
                                }
                            } else if (IMAGE_REL.equals(rel)) {
                                if (cover == null) {
                                    cover = absolute(linkHref, origin);
                                }
                            } else if (SERIES_REL.equals(rel)) {
                                // Series is not a metadata element in BookOrbit:
                                // it rides on this link's title attribute.
                                if (seriesTitle == null) {
                                    seriesTitle = linkTitle;
                                }
                            } else if (SUBSECTION_REL.equals(rel)) {
                                sectionHref = absolute(linkHref, origin);
                            }
                        }
                        break;
                    case XmlPullParser.END_TAG:
                        if ("author".equals(name)) {
                            inAuthor = false;
                        } else if ("entry".equals(name)) {
                            inEntry = false;
                            Matcher bookId = id == null ? null : BOOK_ID.matcher(id.trim());
                            if (bookId != null && bookId.matches()) {
                                String series = null;
                                Double seriesIndex = null;
                                if (seriesTitle != null && !seriesTitle.trim().isEmpty()) {
                                    SeriesTitle.Parsed parsed = SeriesTitle.parse(seriesTitle);
                                    series = parsed.name;
                                    seriesIndex = parsed.index;
                                }
                                feed.books.add(new Book(
                                        Integer.parseInt(bookId.group(1)),
                                        title, author, series, seriesIndex, updated,
                                        cover, acquisition, format));
                            } else if (sectionHref != null) {
                                feed.sections.add(new Nav(title, sectionHref));
                            }
                        }
                        break;
                    case XmlPullParser.START_DOCUMENT:
                    case XmlPullParser.END_DOCUMENT:
                        break;
                    default:
                        break;
                }
                // Pagination is a feed-level link, outside any entry.
                if (event == XmlPullParser.START_TAG && "link".equals(name) && !inEntry) {
                    String rel = parser.getAttributeValue(null, "rel");
                    String linkHref = parser.getAttributeValue(null, "href");
                    if ("next".equals(rel) && linkHref != null) {
                        feed.next = absolute(linkHref, origin);
                    }
                }
                event = parser.next();
            }
        } catch (Exception e) {
            throw new IOException("could not parse BookOrbit OPDS: " + e.getMessage(), e);
        }
        return feed;
    }

    /** Resolves a possibly relative href against the BookOrbit origin. */
    private static String absolute(String href, String origin) {
        if (href.startsWith("http://") || href.startsWith("https://")) {
            return href;
        }
        if (href.startsWith("/")) {
            return origin + href;
        }
        return origin + "/" + href;
    }

    // ----------------------------------------------------------------- base

    /**
     * Reduces either the host or the full OPDS URL to {@code scheme://authority}.
     *
     * <p>Parsed by hand rather than with {@link java.net.URI}: a host that the
     * JDK considers syntactically invalid would otherwise fail the whole
     * feature, and all that is needed here is "everything before the first
     * slash".
     */
    static String normalizeOrigin(String baseUrl) throws IOException {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IOException("no BookOrbit address configured");
        }
        String url = baseUrl.trim();
        String lower = url.toLowerCase(Locale.ROOT);
        String scheme = "https";
        if (lower.startsWith("http://")) {
            scheme = "http";
            url = url.substring("http://".length());
        } else if (lower.startsWith("https://")) {
            url = url.substring("https://".length());
        }
        int end = url.length();
        int slash = url.indexOf('/');
        if (slash >= 0 && slash < end) {
            end = slash;
        }
        int query = url.indexOf('?');
        if (query >= 0 && query < end) {
            end = query;
        }
        int fragment = url.indexOf('#');
        if (fragment >= 0 && fragment < end) {
            end = fragment;
        }
        String authority = url.substring(0, end).trim();
        if (authority.isEmpty()) {
            throw new IOException("BookOrbit address has no host: " + baseUrl);
        }
        return scheme + "://" + authority;
    }
}
