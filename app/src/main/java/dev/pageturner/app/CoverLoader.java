package dev.pageturner.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal cover loader: memory LRU, disk cache, and downsampling.
 *
 * <p>The app has no image dependency, and covers come from CWA behind basic
 * auth, so {@code ImageView} URL helpers would not work anyway. Every cover is
 * decoded at the size the grid actually needs — a full-size cover costs roughly
 * a megabyte of heap, and a shelf of them is an OutOfMemoryError.
 */
public final class CoverLoader {

    /** Called on the main thread with the bitmap, or null when unavailable. */
    public interface Callback {
        void onCover(Bitmap bitmap);
    }

    private static final int MEMORY_BUDGET = 24 * 1024 * 1024;
    private static final int MAX_DOWNLOAD_BYTES = 4 * 1024 * 1024;
    private static final int TIMEOUT_MS = 12000;

    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(MEMORY_BUDGET) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final File dir;
    private final String scope;
    private final String authHeader;

    /**
     * @param scope names the backend and account whose covers are cached here,
     *     so two libraries sharing a URL cannot reuse each other's images
     */
    public CoverLoader(File cacheDir, String scope, String user, String password) {
        this.dir = new File(cacheDir, "covers");
        if (!dir.exists() && !dir.mkdirs()) {
            // A missing cache directory is not fatal; covers simply refetch.
            dir.getParentFile();
        }
        this.scope = scope == null ? "" : scope;
        this.authHeader = buildAuth(user, password);
    }

    public void load(String url, int targetPx, Callback callback) {
        if (url == null || url.isEmpty()) {
            callback.onCover(null);
            return;
        }
        String memoryKey = url + "#" + targetPx;
        Bitmap cached = memory.get(memoryKey);
        if (cached != null) {
            callback.onCover(cached);
            return;
        }
        pool.execute(() -> {
            byte[] data = readDisk(url);
            if (data == null) {
                data = download(url);
                if (data != null) {
                    writeDisk(url, data);
                }
            }
            Bitmap bitmap = data == null ? null : decodeSampled(data, targetPx);
            if (bitmap != null) {
                memory.put(memoryKey, bitmap);
            }
            final Bitmap result = bitmap;
            ui.post(() -> callback.onCover(result));
        });
    }

    public void shutdown() {
        pool.shutdownNow();
    }

    // --------------------------------------------------------------- fetch

    private byte[] download(String url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (authHeader != null) {
                connection.setRequestProperty("Authorization", authHeader);
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
                byte[] buffer = new byte[16 * 1024];
                int total = 0;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_DOWNLOAD_BYTES) {
                        return null;
                    }
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static Bitmap decodeSampled(byte[] data, int targetPx) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / (sample * 2) >= targetPx) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    // --------------------------------------------------------------- disk

    private byte[] readDisk(String url) {
        File file = fileFor(url);
        if (!file.isFile()) {
            return null;
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private void writeDisk(String url, byte[] data) {
        try (FileOutputStream out = new FileOutputStream(fileFor(url))) {
            out.write(data);
        } catch (IOException ignored) {
            // Cache writes are best effort.
        }
    }

    private File fileFor(String url) {
        return new File(dir, sha1(scope + "\n" + url) + ".img");
    }

    private static String sha1(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static String buildAuth(String user, String password) {
        if (user == null || user.isEmpty()) {
            return null;
        }
        String token = user + ":" + (password == null ? "" : password);
        return "Basic " + android.util.Base64.encodeToString(
                token.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
    }
}
