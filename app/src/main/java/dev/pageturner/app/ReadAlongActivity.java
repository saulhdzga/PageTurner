package dev.pageturner.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.KindleClient;
import dev.pageturner.core.KindleStatus;
import dev.pageturner.core.PageMatcher;
import dev.pageturner.core.PageText;
import dev.pageturner.core.Protocol;

/**
 * Read along: plays a pre-generated audiobook for the book open on the Kindle
 * and turns the page when the spoken sentences leave the page.
 *
 * <p>The audiobook carries per-sentence timings, so the page boundary is a
 * timestamp, not a guess. The page is located in that same text stream by
 * {@link PageMatcher} and the player is seeked to the first sentence of the
 * page, which keeps audio and screen together even if the user turned pages
 * manually before starting.
 */
public class ReadAlongActivity extends Activity {

    public static final String EXTRA_HOST = "kindle_host";

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";

    private static final int BG = 0xFF111111;
    private static final int CARD = 0xFF1C1C20;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;
    private static final int ACCENT = 0xFF2D4A6B;
    private static final int ERROR = 0xFFD98A8A;

    private static final long POLL_MS = 500;
    /** A page turn that fails this many times in a row stops with an error. */
    private static final int MAX_FAILURES = 3;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String host;
    private MediaPlayer player;
    private AudiobookAlignment alignment;
    private volatile PageMatcher matcher;

    private int startUnit = -1;
    private int endUnit = -1;
    /** True once playback was seen inside the current page range. */
    private boolean heardStart;
    private long seekAt;
    /** A page turn or a text fetch is in flight; polls must not overlap it. */
    private boolean turning;
    /** The Kindle advanced but its new page text has not arrived yet. */
    private boolean awaitingText;
    private int failures;
    private boolean polling;
    private boolean released;

    private TextView bookLabel;
    private TextView pageLabel;
    private TextView sentenceLabel;
    private TextView statusLabel;
    private Button playButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) {
            host = prefs.getString(KEY_IP, null);
        }
        setContentView(buildUi());
        playButton.setEnabled(false);
        if (host == null) {
            fail("No Kindle selected. Scan for one on the main screen first.");
            return;
        }
        load();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        released = true;
        polling = false;
        ui.removeCallbacks(poll);
        if (player != null) {
            try {
                player.release();
            } catch (IllegalStateException ignored) {
                // already released
            }
            player = null;
        }
        net.shutdownNow();
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        int pad = dp(16);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, dp(12), pad, dp(4));

        TextView title = new TextView(this);
        title.setText("Read along");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView hostLabel = new TextView(this);
        hostLabel.setText(host == null ? "no device" : host);
        hostLabel.setTextColor(MUTED);
        hostLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        header.addView(hostLabel);

        root.addView(header);

        bookLabel = new TextView(this);
        bookLabel.setTextColor(TEXT);
        bookLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bookLabel.setPadding(pad, 0, pad, dp(2));
        root.addView(bookLabel);

        pageLabel = new TextView(this);
        pageLabel.setTextColor(MUTED);
        pageLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pageLabel.setPadding(pad, 0, pad, dp(8));
        root.addView(pageLabel);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(CARD);
        LinearLayout.LayoutParams scrollParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollParams.setMargins(pad, 0, pad, dp(8));
        root.addView(scroll, scrollParams);

        sentenceLabel = new TextView(this);
        sentenceLabel.setTextColor(TEXT);
        sentenceLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        sentenceLabel.setLineSpacing(dp(4), 1f);
        sentenceLabel.setPadding(dp(16), dp(16), dp(16), dp(16));
        scroll.addView(sentenceLabel, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusLabel = new TextView(this);
        statusLabel.setTextColor(MUTED);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusLabel.setPadding(pad, 0, pad, dp(6));
        root.addView(statusLabel);

        playButton = new Button(this);
        playButton.setText("Play");
        playButton.setAllCaps(false);
        playButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        playButton.setTextColor(TEXT);
        playButton.setBackgroundColor(ACCENT);
        playButton.setOnClickListener(v -> togglePlay());
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        playParams.setMargins(pad, 0, pad, dp(16));
        root.addView(playButton, playParams);

        return root;
    }

    private void status(String text) {
        statusLabel.setTextColor(MUTED);
        statusLabel.setText(text == null ? "" : text);
    }

    private void fail(String message) {
        halt();
        statusLabel.setTextColor(ERROR);
        statusLabel.setText(message);
        playButton.setText("Play");
        playButton.setEnabled(false);
    }

    private void halt() {
        polling = false;
        ui.removeCallbacks(poll);
        if (player != null) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
                // player not in a state that can pause
            }
        }
    }

    // ------------------------------------------------------------- loading

    private void load() {
        status("Reading the Kindle...");
        net.execute(() -> {
            try {
                KindleStatus state = KindleClient.status(host);
                if (!state.inBook || state.book.trim().isEmpty()) {
                    ui.post(() -> fail("No book is open on the Kindle. Open one and try again."));
                    return;
                }

                String slug = PageMatcher.slugFor(state.book);
                File dir = new File(getFilesDir(), "audiobooks" + File.separator + slug);
                File alignmentFile = new File(dir, "alignment.json");
                if (!alignmentFile.isFile()) {
                    ui.post(() -> fail("No audiobook for " + state.title()
                            + ".\nExpected: " + alignmentFile.getAbsolutePath()));
                    return;
                }

                AudiobookAlignment loaded;
                try {
                    loaded = AudiobookAlignment.load(alignmentFile);
                } catch (IOException e) {
                    ui.post(() -> fail(alignmentFile.getAbsolutePath() + "\n" + e.getMessage()));
                    return;
                }

                File audio = new File(dir, loaded.audioName);
                if (!audio.isFile()) {
                    ui.post(() -> fail("Audio file missing.\nExpected: "
                            + audio.getAbsolutePath()));
                    return;
                }

                PageMatcher built = PageMatcher.of(loaded.texts());
                PageText page = KindleClient.pageText(host);
                int[] range = built.locate(page.text);
                ui.post(() -> begin(loaded, built, audio, page, range));
            } catch (IOException e) {
                ui.post(() -> fail("Kindle at " + host + ": " + e.getMessage()));
            }
        });
    }

    private void begin(AudiobookAlignment loaded, PageMatcher built, File audio,
                       PageText page, int[] range) {
        if (released) {
            return;
        }
        alignment = loaded;
        matcher = built;
        bookLabel.setText(loaded.title);
        pageLabel.setText("Page " + page.page + " / " + page.pages);
        playButton.setEnabled(true);

        if (range == null) {
            fail("Page " + page.page + " is not in the audiobook text. "
                    + "Start from a page the generator covered.");
            return;
        }

        try {
            player = new MediaPlayer();
            player.setDataSource(audio.getAbsolutePath());
            player.prepare();
            player.setOnCompletionListener(mp -> onAudioEnded());
            player.setOnErrorListener((mp, what, extra) -> {
                fail("Playback failed (MediaPlayer " + what + "/" + extra + ").");
                return true;
            });
        } catch (Exception e) {
            fail("Cannot play " + audio.getAbsolutePath() + "\n" + e.getMessage());
            return;
        }

        applyRange(page, range);
        player.start();
        playButton.setText("Pause");
        startPolling();
    }

    // -------------------------------------------------------------- playback

    private void togglePlay() {
        if (player == null || released) {
            return;
        }
        try {
            if (player.isPlaying()) {
                player.pause();
                playButton.setText("Play");
                polling = false;
                ui.removeCallbacks(poll);
            } else {
                player.start();
                playButton.setText("Pause");
                startPolling();
            }
        } catch (IllegalStateException e) {
            fail("Playback failed: " + e.getMessage());
        }
    }

    private void applyRange(PageText page, int[] range) {
        startUnit = range[0];
        endUnit = Math.max(range[0], range[1]);
        pageLabel.setText("Page " + page.page + " / " + page.pages);

        long startMs = alignment.units.get(startUnit).startMs();
        heardStart = false;
        seekAt = SystemClock.elapsedRealtime();
        if (player != null) {
            player.seekTo((int) Math.max(0, Math.min(Integer.MAX_VALUE, startMs)));
        }
        updateSentence(startMs);
    }

    private void startPolling() {
        polling = true;
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, POLL_MS);
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (released || !polling) {
                return;
            }
            if (player != null && alignment != null) {
                int position = -1;
                try {
                    position = player.getCurrentPosition();
                } catch (IllegalStateException ignored) {
                    // player is being torn down
                }
                if (position >= 0) {
                    updateSentence(position);
                    if (player.isPlaying() && !turning) {
                        if (awaitingText) {
                            fetchPageText();
                        } else if (startUnit >= 0 && endUnit >= 0) {
                            maybeAdvance(position);
                        }
                    }
                }
            }
            ui.postDelayed(this, POLL_MS);
        }
    };

    /**
     * Turns the page once the page's last sentence has finished.
     *
     * <p>{@link #heardStart} keeps a seek from firing immediately: right after
     * {@code seekTo} the player can still report the old position, which is
     * already past the new page's end. A seek that overshoots a very short
     * range is handled by the two-second fallback.
     */
    private void maybeAdvance(int position) {
        long startMs = alignment.units.get(startUnit).startMs();
        long endMs = alignment.units.get(endUnit).endMs();

        if (!heardStart) {
            if (position >= startMs && position < endMs) {
                heardStart = true;
            } else if (position >= endMs
                    && SystemClock.elapsedRealtime() - seekAt > 2000) {
                heardStart = true;
            }
        }
        if (heardStart && position >= endMs) {
            advance();
        }
    }

    private void advance() {
        if (turning) {
            return;
        }
        turning = true;
        status("Turning...");
        net.execute(() -> {
            try {
                String reply = Protocol.send(host, Protocol.CMD_NEXT, 3000);
                if (!Protocol.REPLY_OK.equals(reply)) {
                    throw new IOException(reply);
                }
            } catch (IOException e) {
                ui.post(() -> turnFailed("next: " + e.getMessage(), false));
                return;
            }
            fetchPageTextOnWorker();
        });
    }

    private void fetchPageText() {
        if (turning) {
            return;
        }
        turning = true;
        net.execute(this::fetchPageTextOnWorker);
    }

    private void fetchPageTextOnWorker() {
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> turnFailed("text: " + e.getMessage(), true));
            return;
        }
        int[] range = matcher == null ? null : matcher.locate(page.text);
        ui.post(() -> onAdvanced(page, range));
    }

    private void onAdvanced(PageText page, int[] range) {
        turning = false;
        awaitingText = false;
        failures = 0;
        if (range == null) {
            fail("Page " + page.page + " is not in the audiobook text. Stopped.");
            return;
        }
        status("Page " + page.page + " / " + page.pages);
        applyRange(page, range);
    }

    private void turnFailed(String detail, boolean textOnly) {
        turning = false;
        // The page turn itself succeeded: retrying it would skip pages, so the
        // next poll only asks for the text again.
        awaitingText = textOnly;
        failures++;
        status("Page turn failed (" + failures + "/" + MAX_FAILURES + "): " + detail);
        if (failures >= MAX_FAILURES) {
            halt();
            statusLabel.setTextColor(ERROR);
            statusLabel.setText("Stopped after " + MAX_FAILURES
                    + " failed page turns: " + detail);
            playButton.setText("Play");
            playButton.setEnabled(false);
        }
    }

    private void updateSentence(long positionMs) {
        if (alignment == null || alignment.units.isEmpty()) {
            return;
        }
        String sentence = alignment.units.get(alignment.unitAt(positionMs)).text;
        if (!sentence.equals(sentenceLabel.getText().toString())) {
            sentenceLabel.setText(sentence);
        }
    }

    private void onAudioEnded() {
        polling = false;
        ui.removeCallbacks(poll);
        playButton.setText("Play");
        playButton.setEnabled(false);
        status("End of audiobook.");
    }

    // --------------------------------------------------------------- utils

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
