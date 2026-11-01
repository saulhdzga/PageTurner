package dev.pageturner.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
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
 * {@link PageMatcher}. A seek is only used when the audio has to move to a new
 * place — starting, or a page turned on the Kindle. After a turn this screen
 * sent itself, playback already sits inside the new page, mid-way through the
 * sentence that straddles the boundary, so only the range moves; seeking back
 * to that sentence's start would replay words the listener already heard.
 */
public class ReadAlongActivity extends Activity {

    public static final String EXTRA_HOST = "kindle_host";

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    private static final String KEY_SPEED = "playback_speed";
    /** Shared with MainActivity: one interaction mode for both screens. */
    private static final String KEY_TOUCH_MODE = "touch_mode";
    private static final int SWIPE_THRESHOLD_DP = 56;

    private static final int BG = 0xFF111111;
    private static final int CARD = 0xFF1C1C20;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;
    private static final int ACCENT = 0xFF2D4A6B;
    private static final int ERROR = 0xFFD98A8A;

    private static final long POLL_MS = 500;
    /**
     * Page re-reads are much slower than position polls: one costs a network
     * round trip to the Kindle, and a manual page turn only needs to be noticed
     * within a couple of seconds.
     */
    private static final long PAGE_CHECK_MS = 2500;
    /** A page turn that fails this many times in a row stops with an error. */
    private static final int MAX_FAILURES = 3;

    private static final float[] SPEEDS = {1.0f, 1.25f, 1.5f, 2.0f};
    private static final String[] SPEED_LABELS = {"1.0x", "1.25x", "1.5x", "2.0x"};

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String host;
    private SharedPreferences prefs;
    private MediaPlayer player;
    private AudiobookAlignment alignment;
    private volatile PageMatcher matcher;

    private int startUnit = -1;
    private int endUnit = -1;
    /** Page number last seen, so a turn made on the Kindle is detectable. */
    private int lastPage = -1;
    /** Playback rate, one of {@link #SPEEDS}. */
    private float speed = 1.0f;
    /** True once playback was seen inside the current page range. */
    private boolean heardStart;
    private long seekAt;
    /** A page turn, a text fetch or a page check is in flight; polls must not overlap it. */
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
    private Button speedButton;
    private LinearLayout turnArea;
    private Button modeButton;
    private boolean touchMode;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) {
            host = prefs.getString(KEY_IP, null);
        }
        speed = supportedSpeed(prefs.getFloat(KEY_SPEED, 1.0f));
        touchMode = prefs.getBoolean(KEY_TOUCH_MODE, false);
        setContentView(buildUi());
        renderTurnArea();
        updateSpeedButton();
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
        stopPolling();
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

        modeButton = new Button(this);
        modeButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        modeButton.setAllCaps(false);
        modeButton.setTextColor(MUTED);
        modeButton.setBackgroundColor(Color.TRANSPARENT);
        modeButton.setOnClickListener(v -> toggleMode());
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeParams.setMargins(dp(8), 0, 0, 0);
        header.addView(modeButton, modeParams);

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

        // Same two interaction modes as the main screen, sharing its pref:
        // big buttons, or one swipe pad (drag left = next, drag right = prev,
        // tap a half to turn). Fixed height so switching modes does not move
        // the sentence text.
        turnArea = new LinearLayout(this);
        turnArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams turnParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120));
        turnParams.setMargins(pad, 0, pad, dp(8));
        root.addView(turnArea, turnParams);

        speedButton = new Button(this);
        speedButton.setAllCaps(false);
        speedButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        speedButton.setTextColor(TEXT);
        speedButton.setBackgroundColor(CARD);
        speedButton.setOnClickListener(v -> cycleSpeed());

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.addView(playButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams speedParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        speedParams.setMargins(dp(8), 0, 0, 0);
        controls.addView(speedButton, speedParams);

        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        playParams.setMargins(pad, 0, pad, dp(16));
        root.addView(controls, playParams);

        return root;
    }

    /** Rebuilds the turn controls; called on start, on rotation and on toggle. */
    private void renderTurnArea() {
        if (turnArea == null) {
            return;
        }
        turnArea.removeAllViews();
        modeButton.setText(touchMode ? "Mode: Touch" : "Mode: Buttons");

        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        turnArea.addView(touchMode ? buildSwipePad() : buildTurnButtons(), fill);
    }

    private View buildTurnButtons() {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);

        Button prev = new Button(this);
        prev.setText("\u2191  Prev");
        prev.setAllCaps(false);
        prev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        prev.setTextColor(TEXT);
        prev.setBackgroundColor(CARD);
        prev.setOnClickListener(v -> turnPage(false));

        Button next = new Button(this);
        next.setText("Next  \u2193");
        next.setAllCaps(false);
        next.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        next.setTextColor(TEXT);
        next.setBackgroundColor(ACCENT);
        next.setOnClickListener(v -> turnPage(true));

        if (landscape) {
            row.addView(prev, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            np.leftMargin = dp(8);
            row.addView(next, np);
        } else {
            row.addView(prev, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            np.topMargin = dp(8);
            row.addView(next, np);
        }
        return row;
    }

    /**
     * A single surface: drag left for next, drag right for prev. A short tap on
     * either half also turns. Deliberately identical to the main screen's pad,
     * so the gesture does not change meaning between screens.
     */
    private View buildSwipePad() {
        FrameLayout pad = new FrameLayout(this);
        pad.setBackgroundColor(CARD);

        TextView hint = new TextView(this);
        hint.setText("swipe  \u2190  next     \u00b7     prev  \u2192");
        hint.setTextColor(MUTED);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hint.setGravity(Gravity.CENTER);
        pad.addView(hint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final float[] downX = new float[1];
        final float[] downY = new float[1];
        final int threshold = dp(SWIPE_THRESHOLD_DP);

        pad.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX[0] = event.getX();
                    downY[0] = event.getY();
                    return true;
                case MotionEvent.ACTION_UP:
                    float dx = event.getX() - downX[0];
                    float dy = event.getY() - downY[0];
                    if (Math.abs(dx) > threshold && Math.abs(dx) > Math.abs(dy)) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        turnPage(dx < 0);
                    } else if (Math.abs(dx) < dp(16) && Math.abs(dy) < dp(16)) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        turnPage(event.getX() > v.getWidth() / 2f);
                    }
                    return true;
                default:
                    return true;
            }
        });

        return pad;
    }

    private void toggleMode() {
        touchMode = !touchMode;
        prefs.edit().putBoolean(KEY_TOUCH_MODE, touchMode).apply();
        renderTurnArea();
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
        stopPolling();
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
                PageMatcher.Range range = built.locateRange(page.text);
                ui.post(() -> begin(loaded, built, audio, page, range));
            } catch (IOException e) {
                ui.post(() -> fail("Kindle at " + host + ": " + e.getMessage()));
            }
        });
    }

    private void begin(AudiobookAlignment loaded, PageMatcher built, File audio,
                       PageText page, PageMatcher.Range range) {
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

        applyRange(page, range, true);
        player.start();
        applySpeed();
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
                stopPolling();
            } else {
                player.start();
                // Some devices drop the rate when playback restarts.
                applySpeed();
                playButton.setText("Pause");
                startPolling();
            }
        } catch (IllegalStateException e) {
            fail("Playback failed: " + e.getMessage());
        }
    }

    private void applyRange(PageText page, PageMatcher.Range range, boolean seek) {
        startUnit = range.firstUnit;
        endUnit = Math.max(range.firstUnit, range.lastUnit);
        lastPage = page.page;
        pageLabel.setText("Page " + page.page + " / " + page.pages);

        long startMs = alignment.units.get(startUnit).startMs();

        if (!seek) {
            // The page turned because we sent `next`: the player is already
            // inside this range, part-way through the sentence that straddles
            // the old and new page. Seeking would replay the beginning of that
            // sentence, which is the whole point of not seeking here. There is
            // also no stale position to guard against, so hearing starts now.
            heardStart = true;
            int position = position();
            updateSentence(position >= 0 ? position : startMs);
            return;
        }

        long targetMs = seekTargetMs(range);
        heardStart = false;
        seekAt = SystemClock.elapsedRealtime();
        if (player != null) {
            player.seekTo((int) Math.min(Integer.MAX_VALUE, Math.max(0, targetMs)));
            if (playing()) {
                // A seek can reset the rate on some devices.
                applySpeed();
            }
        }
        updateSentence(targetMs);
    }

    /**
     * Where inside the first unit of the page playback should resume.
     *
     * <p>The page may start part-way through a sentence, so the unit's start is
     * too early. Sentence timings carry no word offsets, but scaling the
     * unit's duration by the fraction of its characters that were skipped
     * lands within a word or two instead of a whole sentence away.
     */
    private long seekTargetMs(PageMatcher.Range range) {
        AudiobookAlignment.Unit unit = alignment.units.get(range.firstUnit);
        double seconds = unit.start + range.firstFraction * (unit.end - unit.start);
        return Math.round(seconds * 1000.0);
    }

    private void startPolling() {
        polling = true;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(pageCheck);
        ui.postDelayed(poll, POLL_MS);
        ui.postDelayed(pageCheck, PAGE_CHECK_MS);
    }

    private void stopPolling() {
        polling = false;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(pageCheck);
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (released || !polling) {
                return;
            }
            if (player != null && alignment != null) {
                int at = position();
                if (at >= 0) {
                    updateSentence(at);
                    if (playing() && !turning) {
                        if (awaitingText) {
                            fetchPageText();
                        } else if (startUnit >= 0 && endUnit >= 0) {
                            maybeAdvance(at);
                        }
                    }
                }
            }
            ui.postDelayed(this, POLL_MS);
        }
    };

    /**
     * Notices pages turned on the Kindle itself.
     *
     * <p>The position poll only knows about our own turns, so without this a
     * manual turn leaves the audio on the previous page until the next
     * boundary. It is deliberately slow and skips while anything else is in
     * flight; it never turns a page, it only follows one.
     */
    private final Runnable pageCheck = new Runnable() {
        @Override
        public void run() {
            if (released || !polling) {
                return;
            }
            // awaitingText means our own turn already happened and only its
            // text is missing; re-reading here would race that retry.
            if (!turning && !awaitingText && matcher != null && playing()) {
                turning = true;
                net.execute(ReadAlongActivity.this::checkPageOnWorker);
            }
            ui.postDelayed(this, PAGE_CHECK_MS);
        }
    };

    /**
     * Turns the page once the page's last sentence has finished.
     *
     * <p>{@link #heardStart} keeps a seek from firing immediately: right after
     * {@code seekTo} the player can still report the old position, which is
     * already past the new page's end. A seek that overshoots a very short
     * range is handled by the two-second fallback. After a turn we made
     * ourselves the flag is set by {@link #applyRange}, because a page turn
     * that does not seek has no stale position to wait out.
     */
    private void maybeAdvance(int positionMs) {
        long startMs = alignment.units.get(startUnit).startMs();
        long endMs = alignment.units.get(endUnit).endMs();

        if (!heardStart) {
            if (positionMs >= startMs && positionMs < endMs) {
                heardStart = true;
            } else if (positionMs >= endMs
                    && SystemClock.elapsedRealtime() - seekAt > 2000) {
                heardStart = true;
            }
        }
        if (heardStart && positionMs >= endMs) {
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
            fetchPageTextOnWorker(false);
        });
    }

    /**
     * Turns a page on request while read-along is running.
     *
     * <p>The audio is allowed to jump: a manual turn is a deliberate change of
     * position, so the range is re-derived and the player seeks to the start of
     * the new page. Pressing Next while paused moves the page without starting
     * playback.
     */
    private void turnPage(boolean forward) {
        if (turning) {
            return;
        }
        turning = true;
        status(forward ? "Next page..." : "Previous page...");
        net.execute(() -> {
            try {
                String reply = Protocol.send(host,
                        forward ? Protocol.CMD_NEXT : Protocol.CMD_PREV, 3000);
                if (!Protocol.REPLY_OK.equals(reply)) {
                    throw new IOException(reply);
                }
            } catch (IOException e) {
                String label = forward ? "next: " : "prev: ";
                ui.post(() -> turnFailed(label + e.getMessage(), false));
                return;
            }
            fetchPageTextOnWorker(true);
        });
    }

    private void fetchPageText() {
        if (turning) {
            return;
        }
        turning = true;
        net.execute(() -> fetchPageTextOnWorker(false));
    }

    private void fetchPageTextOnWorker(boolean seek) {
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> turnFailed("text: " + e.getMessage(), true));
            return;
        }
        PageMatcher.Range range = matcher == null ? null : matcher.locateRange(page.text);
        ui.post(() -> onAdvanced(page, range, seek));
    }

    private void onAdvanced(PageText page, PageMatcher.Range range, boolean seek) {
        turning = false;
        awaitingText = false;
        failures = 0;
        if (range == null) {
            fail("Page " + page.page + " is not in the audiobook text. Stopped.");
            return;
        }
        status("Page " + page.page + " / " + page.pages);
        // Our own turn leaves the audio alone (it is already mid-sentence at
        // the boundary); a manual turn has to jump to the new page.
        applyRange(page, range, seek);
    }

    /**
     * Reads the current page without touching the Kindle's navigation. Runs on
     * the network executor; the reply is applied on the UI thread.
     */
    private void checkPageOnWorker() {
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> pageCheckFailed(e.getMessage()));
            return;
        }
        PageMatcher.Range range = matcher == null ? null : matcher.locateRange(page.text);
        ui.post(() -> onPageChecked(page, range));
    }

    private void onPageChecked(PageText page, PageMatcher.Range range) {
        turning = false;
        if (released || !polling) {
            // Paused or torn down while the read was in flight; the page will
            // be picked up again on the next check after resuming.
            return;
        }
        failures = 0;
        if (page.page <= 0 || page.page == lastPage) {
            return;
        }
        if (range == null) {
            fail("Page " + page.page + " is not in the audiobook text. Stopped.");
            return;
        }
        // Turned on the Kindle: the audio has to jump to wherever the reader
        // went, so this one seeks. Nothing here ever turns a page.
        status("Page " + page.page + " / " + page.pages + " (turned on the Kindle)");
        applyRange(page, range, true);
    }

    private void pageCheckFailed(String detail) {
        turning = false;
        if (released || !polling) {
            return;
        }
        failures++;
        status("Page check failed (" + failures + "/" + MAX_FAILURES + "): " + detail);
        if (failures >= MAX_FAILURES) {
            halt();
            statusLabel.setTextColor(ERROR);
            statusLabel.setText("Stopped after " + MAX_FAILURES
                    + " failed page checks: " + detail);
            playButton.setText("Play");
            playButton.setEnabled(false);
        }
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
        stopPolling();
        playButton.setText("Play");
        playButton.setEnabled(false);
        status("End of audiobook.");
    }

    // ---------------------------------------------------------------- speed

    private void cycleSpeed() {
        speed = SPEEDS[(speedIndex(speed) + 1) % SPEEDS.length];
        prefs.edit().putFloat(KEY_SPEED, speed).apply();
        updateSpeedButton();
        // Applied only while playing: on some devices setPlaybackParams on a
        // paused player resumes it, which would make the button start audio.
        // Otherwise the rate is applied by the next start or seek.
        if (playing()) {
            applySpeed();
        }
    }

    /**
     * Pushes the current rate into the player.
     *
     * <p>Pitch is pinned to 1.0 so the narrator's voice keeps its register.
     * Rate is not compensated anywhere else in the sync loop: page turns are
     * driven by media position, which already advances faster at higher rates.
     */
    private void applySpeed() {
        if (player == null) {
            updateSpeedButton();
            return;
        }
        try {
            player.setPlaybackParams(new PlaybackParams().setSpeed(speed).setPitch(1.0f));
        } catch (IllegalArgumentException | IllegalStateException e) {
            // Some devices or codecs refuse rate changes outright. Chipmunk
            // audio is worse than normal speed, so report it and fall back.
            float rejected = speed;
            speed = 1.0f;
            prefs.edit().putFloat(KEY_SPEED, speed).apply();
            status("Speed " + labelFor(rejected) + " rejected by the device ("
                    + e.getMessage() + "); using 1.0x.");
            try {
                player.setPlaybackParams(new PlaybackParams().setSpeed(1.0f).setPitch(1.0f));
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // the player is being torn down; the default is already 1.0x
            }
        }
        updateSpeedButton();
    }

    private void updateSpeedButton() {
        if (speedButton == null) {
            return;
        }
        String label = labelFor(speed);
        int wpm = alignment == null ? 0 : alignment.wordsPerMinute;
        speedButton.setText(wpm > 0 ? label + " \u00b7 ~" + wpm + " wpm" : label);
    }

    private static String labelFor(float value) {
        return SPEED_LABELS[speedIndex(value)];
    }

    private static int speedIndex(float value) {
        for (int i = 0; i < SPEEDS.length; i++) {
            if (SPEEDS[i] == value) {
                return i;
            }
        }
        return 0;
    }

    /** Ignores a stored rate that is no longer offered. */
    private static float supportedSpeed(float stored) {
        return SPEEDS[speedIndex(stored)];
    }

    // --------------------------------------------------------------- utils

    private boolean playing() {
        if (player == null) {
            return false;
        }
        try {
            return player.isPlaying();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    private int position() {
        if (player == null) {
            return -1;
        }
        try {
            return player.getCurrentPosition();
        } catch (IllegalStateException e) {
            return -1;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
