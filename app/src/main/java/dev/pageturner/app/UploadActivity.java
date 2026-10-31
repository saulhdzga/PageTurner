package dev.pageturner.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Receives an EPUB opened or shared from another app and offers to add it to
 * the CWA library.
 *
 * <p>Registered for {@code application/epub+zip} on both VIEW and SEND, so a
 * download manager or a file browser can hand a book straight over.
 */
public class UploadActivity extends Activity {

    private static final String PREFS = "pageturn";
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CWA_USER = "cwa_user";
    private static final String KEY_CWA_PASS = "cwa_pass";
    private static final String KEY_CF_ID = "cf_access_id";
    private static final String KEY_CF_SECRET = "cf_access_secret";

    private static final int BG = 0xFF111111;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private Uri fileUri;
    private String fileName;
    private TextView statusLabel;
    private Button uploadButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        fileUri = extractUri(getIntent());
        fileName = fileUri == null ? null : displayName(fileUri);
        setContentView(buildUi());
        if (fileUri == null) {
            statusLabel.setText("No file was received");
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.shutdownNow();
    }

    private static Uri extractUri(Intent intent) {
        if (intent == null) {
            return null;
        }
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        return intent.getData();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through to the path segment.
        }
        String last = uri.getLastPathSegment();
        return last == null ? "book.epub" : last;
    }

    private android.view.View buildUi() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Add to CWA");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView name = new TextView(this);
        name.setText(fileName == null ? "" : fileName);
        name.setTextColor(TEXT);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setPadding(0, dp(12), 0, dp(4));
        root.addView(name);

        statusLabel = new TextView(this);
        statusLabel.setTextColor(MUTED);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusLabel.setPadding(0, dp(8), 0, dp(16));
        root.addView(statusLabel);

        uploadButton = new Button(this);
        uploadButton.setText("Upload to CWA");
        uploadButton.setAllCaps(false);
        uploadButton.setOnClickListener(v -> upload());
        root.addView(uploadButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return root;
    }

    private void upload() {
        final String url = prefs.getString(KEY_CWA_URL, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");
        final String user = prefs.getString(KEY_CWA_USER, "");
        final String pass = prefs.getString(KEY_CWA_PASS, "");
        if (url.isEmpty()) {
            statusLabel.setText("Configure CWA in the library settings first");
            return;
        }
        if (cfId.isEmpty() || cfSecret.isEmpty()) {
            statusLabel.setText("Add the Cloudflare Access token in the library settings");
            return;
        }
        uploadButton.setEnabled(false);
        statusLabel.setText("reading file…");

        final Uri uri = fileUri;
        final String name = fileName;
        net.execute(() -> {
            String message;
            try {
                byte[] data = read(uri);
                if (data.length == 0) {
                    throw new IllegalStateException("file is empty");
                }
                ui.post(() -> statusLabel.setText("uploading " + data.length / 1024 + " KB…"));
                message = CwaUploader.upload(url, cfId, cfSecret, name, data);
            } catch (Exception e) {
                message = "failed: " + e.getMessage();
            }
            final String finalMessage = message;
            ui.post(() -> {
                statusLabel.setText(finalMessage);
                uploadButton.setEnabled(true);
            });
        });
    }

    private byte[] read(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IllegalStateException("could not open the file");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
