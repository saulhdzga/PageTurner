package dev.pageturner.app;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Uploads an EPUB into the CWA library.
 *
 * <p>Calibre-Web's upload route (verified in {@code cps/editbooks.py}) is
 * {@code POST /upload}, multipart, file field {@code btn-upload}, behind
 * {@code @login_required_if_no_ano} and {@code @upload_required}. CSRF is
 * enforced app-wide ({@code CSRFProtect}), so a {@code csrf_token} form field
 * is mandatory — without it the POST is rejected before it reaches the handler.
 *
 * <p>A session cookie is required too, so the uploader logs in first and reuses
 * the token from the authenticated page.
 */
public final class CwaUploader {

    private static final int TIMEOUT_MS = 20000;
    private static final Pattern CSRF = Pattern.compile(
            "name=\"csrf_token\"[^>]*value=\"([^\"]+)\"");
    private static final Pattern CSRF_ALT = Pattern.compile(
            "value=\"([^\"]+)\"[^>]*name=\"csrf_token\"");

    private CwaUploader() {
    }

    /** Logs in and uploads one file. Returns a human-readable outcome. */
    public static String upload(String baseUrl, String user, String password,
                                String fileName, byte[] data) throws IOException {
        String base = normalizeBase(baseUrl);
        installCookieJar();

        String token = login(base, user, password);
        // The upload page carries a token bound to this session; reuse the one
        // we already have if the page cannot be parsed.
        String pageToken = fetchCsrf(base + "/", token);
        if (pageToken != null) {
            token = pageToken;
        }
        return postFile(base + "/upload", token, fileName, data);
    }

    private static void installCookieJar() {
        CookieManager manager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        CookieHandler.setDefault(manager);
    }

    static String normalizeBase(String baseUrl) throws IOException {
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
        // Callers may have configured the OPDS URL.
        if (url.endsWith("/opds")) {
            url = url.substring(0, url.length() - 5);
        }
        return url;
    }

    private static String login(String base, String user, String password) throws IOException {
        String loginPage = get(base + "/login");
        String token = extractToken(loginPage);
        if (token == null) {
            throw new IOException("could not find a CSRF token on the login page");
        }
        String body = "username=" + enc(user)
                + "&password=" + enc(password)
                + "&csrf_token=" + enc(token)
                + "&submit=Login";
        HttpURLConnection connection = open(base + "/login", "POST");
        connection.setRequestProperty("Content-Type",
                "application/x-www-form-urlencoded");
        connection.setDoOutput(true);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = connection.getResponseCode();
        String location = connection.getHeaderField("Location");
        connection.disconnect();
        if (code == 401) {
            throw new IOException("CWA rejected the credentials (401)");
        }
        if (code >= 400) {
            throw new IOException("login failed with HTTP " + code);
        }
        // A successful login redirects; a failed one re-renders the form.
        if (location == null) {
            throw new IOException("login did not establish a session (check user/password)");
        }
        return token;
    }

    private static String fetchCsrf(String url, String fallback) {
        try {
            String token = extractToken(get(url));
            return token != null ? token : fallback;
        } catch (IOException e) {
            return fallback;
        }
    }

    private static String get(String url) throws IOException {
        HttpURLConnection connection = open(url, "GET");
        try {
            int code = connection.getResponseCode();
            if (code >= 400) {
                throw new IOException("HTTP " + code + " for " + url);
            }
            try (InputStream in = connection.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String postFile(String url, String token, String fileName, byte[] data)
            throws IOException {
        String boundary = "----PageTurner" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream(data.length + 2048);

        writeField(body, boundary, "csrf_token", token);

        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"btn-upload\"; filename=\""
                + fileName.replace("\"", "") + "\"\r\n").getBytes(StandardCharsets.UTF_8));
        body.write("Content-Type: application/epub+zip\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(data);
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpURLConnection connection = open(url, "POST");
        connection.setRequestProperty("Content-Type",
                "multipart/form-data; boundary=" + boundary);
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.size());
        try (OutputStream out = connection.getOutputStream()) {
            body.writeTo(out);
        }
        int code = connection.getResponseCode();
        String response;
        try (InputStream in = code >= 400
                ? connection.getErrorStream() : connection.getInputStream()) {
            response = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        }
        connection.disconnect();

        if (code >= 400) {
            throw new IOException("upload failed with HTTP " + code);
        }
        String lower = response.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("already") || lower.contains("duplicate")) {
            return "already in the CWA library";
        }
        if (lower.contains("error") && !lower.contains("\"location\"")) {
            return "CWA reported an error while importing";
        }
        return "uploaded";
    }

    private static void writeField(ByteArrayOutputStream body, String boundary,
                                   String name, String value) throws IOException {
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "PageTurner/0.1");
        return connection;
    }

    private static String extractToken(String html) {
        if (html == null) {
            return null;
        }
        Matcher matcher = CSRF.matcher(html);
        if (matcher.find()) {
            return matcher.group(1);
        }
        matcher = CSRF_ALT.matcher(html);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }

    private static String enc(String value) {
        try {
            return java.net.URLEncoder.encode(
                    value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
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
}
