package dev.pageturner.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Drops an EPUB into CWA's ingest folder.
 *
 * <p>No login, no session, no CSRF: the endpoint is a write-only receiver that
 * writes into the folder CWA already watches, and authentication happens at the
 * Cloudflare edge via an Access service token. That keeps the Calibre-Web admin
 * — {@code /login}, {@code /upload} — off the public hostname, as intended.
 */
public final class CwaUploader {

    private static final int TIMEOUT_MS = 60000;

    private CwaUploader() {
    }

    /**
     * @param baseUrl  public CWA address, e.g. {@code https://books.example.dev}
     * @param clientId Cloudflare Access service token client id
     * @param secret   Cloudflare Access service token secret
     */
    public static String upload(String baseUrl, String clientId, String secret,
                                String fileName, byte[] data) throws IOException {
        if (clientId == null || clientId.isEmpty() || secret == null || secret.isEmpty()) {
            throw new IOException("no Cloudflare Access token configured");
        }
        String url = normalizeBase(baseUrl) + "/ingest";

        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(data.length);
        connection.setRequestProperty("CF-Access-Client-Id", clientId);
        connection.setRequestProperty("CF-Access-Client-Secret", secret);
        connection.setRequestProperty("X-Filename", fileName);
        connection.setRequestProperty("Content-Type", "application/epub+zip");

        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(data);
            }
            int code = connection.getResponseCode();
            String body;
            try (InputStream in = code >= 400
                    ? connection.getErrorStream() : connection.getInputStream()) {
                body = in == null ? "" : readAll(in);
            }
            if (code == 403) {
                throw new IOException("Access rejected the token (403)");
            }
            if (code == 400) {
                throw new IOException("CWA ingest rejected the file: " + trim(body));
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("upload failed with HTTP " + code);
            }
            return "added to the ingest folder";
        } finally {
            connection.disconnect();
        }
    }

    private static String normalizeBase(String baseUrl) throws IOException {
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
        if (url.endsWith("/opds")) {
            url = url.substring(0, url.length() - 5);
        }
        return url;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String trim(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 120 ? value.substring(0, 120) : value;
    }
}
