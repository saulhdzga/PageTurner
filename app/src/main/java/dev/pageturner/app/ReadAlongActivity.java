package dev.pageturner.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.KindleClient;
import dev.pageturner.core.KindleStatus;
import dev.pageturner.core.PageMatcher;
import dev.pageturner.core.PageText;
import dev.pageturner.core.PassageLocator;
import dev.pageturner.core.ProgressEntry;
import dev.pageturner.core.Protocol;
import dev.pageturner.core.Reanchor;
import dev.pageturner.core.Resume;
import dev.pageturner.core.ResumeLocator;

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

    private static final String TAG = "PageTurner/media";

    /** Transport this screen can honour: real audio, plus page turns. */
    private static final long TRANSPORT_ACTIONS = PlaybackState.ACTION_PLAY
            | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_SKIP_TO_NEXT
            | PlaybackState.ACTION_SKIP_TO_PREVIOUS;

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    private static final String KEY_SPEED = "playback_speed";
    /** Shared with the library screen: the lab host and its Access token. */
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CF_ID = "cf_access_id";
    private static final String KEY_CF_SECRET = "cf_access_secret";
    /** Needed to find the library cache the library screen wrote. */
    private static final String KEY_CWA_USER = "cwa_user";
    /** Shared with MainActivity: one interaction mode for both screens. */
    private static final String KEY_PAD_VERTICAL = "pad_vertical";
    private static final int SWIPE_THRESHOLD_DP = 56;

    private static final long POLL_MS = 500;
    /**
     * Page re-reads are much slower than position polls: one costs a network
     * round trip to the Kindle, and a manual page turn only needs to be noticed
     * within a couple of seconds.
     */
    private static final long PAGE_CHECK_MS = 2500;
    /**
     * A full page of text is far more expensive than a page number, so the
     * windowed re-anchor runs on its own slow timer. Page checks ask the
     * Kindle's {@code status} (a few dozen bytes); only this loop and a page
     * turn ask for {@code text}.
     */
    private static final long REANCHOR_MS = 12_000;
    /**
     * The Kindle's own state changes slowly, so the heartbeat is deliberately
     * slower than any page poll. Twenty seconds is also the scale of the window
     * between a Kindle entering its screensaver and actually suspending (15 s
     * on the reference device), which is the only time {@code screen} can be
     * reported as sleeping.
     */
    private static final long HEARTBEAT_MS = 20_000;
    /**
     * Also verify the page after this many placements. A page turn already
     * fetched its text, but three turns without a periodic check is enough for
     * a one-page drift to become three pages of narration.
     */
    private static final int REANCHOR_EVERY_PAGES = 3;
    /** A page turn that fails this many times in a row stops with an error. */
    private static final int MAX_FAILURES = 3;
    /**
     * Backoff for failures the phone caused, not the page turn: 2 s, 5 s,
     * 15 s, then every 30 s. These never count toward {@link #MAX_FAILURES},
     * because a screen that switched off is not a broken page.
     */
    private static final long[] NET_BACKOFF_MS = {2000, 5000, 15000, 30000};

    private static final float[] SPEEDS = {1.0f, 1.25f, 1.5f, 2.0f};
    private static final String[] SPEED_LABELS = {"1.0x", "1.25x", "1.5x", "2.0x"};

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String host;
    private SharedPreferences prefs;
    private MediaPlayer player;
    /**
     * Owns media-button routing while this screen is alive. The remote keeps a
     * skip-only session for the band; this one carries the real transport.
     */
    private MediaSession mediaSession;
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
    /** Real failures in a row (page turn, HTTP, dead Kindle); capped below. */
    private int failures;
    /** The phone is refusing sends: retry on {@link #NET_BACKOFF_MS}, never cap. */
    private boolean netBlocked;
    /** Environmental failures in a row, which pick the backoff step. */
    private int netFailures;
    /** Playback was suspended to survive a block and should resume by itself. */
    private boolean resumeAfterBlock;
    /** The page on screen whose text no probe could place; non-null in the miss state. */
    private PageText missedPage;
    /**
     * The audio is playing a page we deliberately skipped. Page checks are
     * suppressed meanwhile: they would see the same unplaceable page and put
     * the screen straight back into the miss state.
     */
    private boolean skipActive;
    /** The title/language check said the audiobook came from another edition. */
    private boolean editionMismatch;
    /**
     * Page placements since the last windowed text check. A placement is any
     * page the audio was moved onto; three of them arm an early re-anchor.
     */
    private int placements;
    /** Last backward correction, so the same target cannot be replayed in a loop. */
    private long lastBackSeekAt = Long.MIN_VALUE;
    private int lastBackSeekTarget = -1;
    /**
     * When the reader last selected a passage to jump to, or {@link Long#MIN_VALUE}.
     * A seek moves the audio, not the page, so the automatic corrections are
     * muted briefly afterwards; without this the page loop undid the jump.
     */
    private long lastManualSeekAt = Long.MIN_VALUE;
    /** Automatic corrections already muted by that seek; only the first is skipped. */
    private int seekMutedCorrections;
    /**
     * The seek landed outside the displayed page's range. From then on the
     * audio is authoritative until a page actually contains it, so the page
     * follows the audio instead of the audio snapping to the page.
     */
    private boolean seekAudioAuthoritative;
    private boolean polling;
    /** The Kindle reported its screensaver; page turns wait for the wake. */
    private boolean asleep;
    /** The heartbeat is armed. It outlives the page poll while asleep. */
    private boolean heartbeatActive;
    /** One status request at a time; a heartbeat never overlaps another. */
    private boolean heartbeatInFlight;
    /** The plugin answered "unknown command": an old build, so stop asking. */
    private boolean heartbeatUnsupported;
    private boolean released;

    private TextView bookLabel;
    /** Host plus the last reported battery, when the plugin reports one. */
    private TextView devicePill;
    /** Page, rate and current words per minute, collapsed into one quiet line. */
    private TextView metaLabel;
    /** Visible rate control: cycling speed is a per-session action, not a hidden one. */
    private Button rateButton;
    private TextView sentenceLabel;
    private TextView statusLabel;
    private Button playButton;
    /** Offered beside the cued position, before the reader commits to it. */
    private TextView startOverButton;
    /** Shown only while the current page cannot be placed in the audiobook. */
    private LinearLayout missArea;
    private Button skipButton;
    private Button resyncButton;
    private LinearLayout turnArea;
    private TextView axisButton;
    private TextView deleteButton;
    /** Files the sentence being spoken under this book's reports. */
    private TextView reportButton;
    /** Shares {@code reports.json} through the app's FileProvider. */
    private TextView shareButton;
    private LinearLayout downloadArea;
    private Button downloadButton;
    private ProgressBar downloadBar;
    private View downloadCard;
    /** Page part of {@link #metaLabel}; empty while no page is known. */
    private String pageText = "";
    /** Page count from the last placement, so a pushed selection can name its page. */
    private int pageCount;
    private boolean padVertical;

    /**
     * Receives "Start audiobook here" pushes for the life of this screen. Null
     * when the port is taken or the activity was never attached to a Kindle.
     */
    private SeekListener seekListener;

    /** Current book's slug under {@code audiobooks/}, also its download URL. */
    private String slug = "";
    private String bookTitle = "";
    private File bookDir;
    /** Catalogue entry waiting to be downloaded; null while checking or unlisted. */
    private AudiobookCatalog.Entry pending;
    private volatile boolean downloading;
    /** Last percent pushed to the UI, so chunks do not flood the main thread. */
    private int reportedPercent = -2;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) {
            host = prefs.getString(KEY_IP, null);
        }
        speed = supportedSpeed(prefs.getFloat(KEY_SPEED, 1.0f));
        padVertical = prefs.getBoolean(KEY_PAD_VERTICAL, false);
        setContentView(buildUi());
        renderTurnArea();
        updateMeta();
        playButton.setEnabled(false);
        setupMediaSession();
        if (host == null) {
            fail("No Kindle selected. Scan for one on the main screen first.");
            return;
        }
        openSeekChannel();
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Re-assert ownership every time the screen comes forward: while it is
        // visible, a Bluetooth pause belongs to this audio, not to a page turn.
        if (mediaSession != null) {
            mediaSession.setActive(true);
        }
        updatePlaybackState();
    }

    @Override
    protected void onDestroy() {
        released = true;
        // The flag outlives the activity otherwise: the window keeps it until
        // the process does, and the next screen would stay lit for no reason.
        setKeepScreenOn(false);
        super.onDestroy();
        stopPolling();
        releaseMediaSession();
        if (seekListener != null) {
            seekListener.close();
            seekListener = null;
        }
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

    // -------------------------------------------------------- media session

    /**
     * Registers the session that makes a Bluetooth speaker control this audio.
     *
     * <p>Play/pause act on playback and never on the Kindle: a pause must not
     * become a page turn, because the Kindle would then report a page it did
     * not navigate to and the sync loop would seek to that page's start.
     * Next/previous stay page turns, matching the remote's band behaviour.
     */
    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "PageTurnerReadAlong");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                Log.i(TAG, "read-along: play");
                play();
            }

            @Override
            public void onPause() {
                Log.i(TAG, "read-along: pause");
                pause();
            }

            @Override
            public void onSkipToNext() {
                Log.i(TAG, "read-along: next page");
                turnPage(true);
            }

            @Override
            public void onSkipToPrevious() {
                Log.i(TAG, "read-along: prev page");
                turnPage(false);
            }
        });

        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setActive(true);
        updatePlaybackState();
    }

    /**
     * Publishes what the player is actually doing.
     *
     * <p>Called on every transition (play, pause, seek, rate change, teardown):
     * the framework extrapolates the position from the last reported one, so
     * stale state would also make the transport act on a stale screen.
     */
    private void updatePlaybackState() {
        if (mediaSession == null) {
            return;
        }
        boolean isPlaying = playing();
        int at = position();
        long position = at < 0 ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : at;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(TRANSPORT_ACTIONS)
                .setState(isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        position, speed)
                .build());
    }

    /** A released session must not keep claiming a state; NONE is the honest one. */
    private void releaseMediaSession() {
        if (mediaSession == null) {
            return;
        }
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(TRANSPORT_ACTIONS)
                .setState(PlaybackState.STATE_NONE, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .build());
        mediaSession.setActive(false);
        mediaSession.release();
        mediaSession = null;
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        int pad = Ui.dp(this, Ui.PAD);
        // Landscape leaves ~336 dp of height on a 20:9 phone, which is not
        // enough for the portrait rhythm. The chrome tightens up there so the
        // sentence card keeps some room and nothing is pushed off-screen.
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int headerTop = Ui.dp(this, landscape ? 12 : 20);
        int turnHeight = Ui.dp(this, landscape ? 96 : 120);
        int playHeight = Ui.dp(this, landscape ? 52 : 56);
        int playBottom = Ui.dp(this, landscape ? 12 : 20);
        int statusBottom = Ui.dp(this, landscape ? 8 : Ui.GAP);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // Header: the screen title and the device it drives. Mode and delete
        // moved onto the book row as micro text so they stop competing with
        // playback for attention.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, headerTop, pad, 0);
        header.addView(Ui.display(this, "Read along"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        devicePill = Ui.pill(this, host == null ? "no device" : host);
        header.addView(devicePill);

        root.addView(header);

        LinearLayout bookRow = new LinearLayout(this);
        bookRow.setOrientation(LinearLayout.HORIZONTAL);
        bookRow.setGravity(Gravity.CENTER_VERTICAL);
        bookRow.setPadding(pad, Ui.dp(this, 4), pad, 0);

        bookLabel = Ui.title(this, "");
        bookLabel.setMaxLines(1);
        bookLabel.setEllipsize(TextUtils.TruncateAt.END);
        bookRow.addView(bookLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        axisButton = Ui.textButton(this, "");
        axisButton.setOnClickListener(v -> toggleAxis());
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeParams.leftMargin = Ui.dp(this, 4);
        bookRow.addView(axisButton, modeParams);

        // Reporting is a book-level note, so it sits with Delete rather than in
        // the transport: it must be reachable while paused, including on a page
        // that failed to match. Enabled once an alignment is loaded, because
        // before that there is no unit index to record.
        reportButton = Ui.textButton(this, "Report");
        reportButton.setEnabled(false);
        reportButton.setOnClickListener(v -> reportSentence());
        LinearLayout.LayoutParams reportParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        reportParams.leftMargin = Ui.dp(this, 4);
        bookRow.addView(reportButton, reportParams);

        shareButton = Ui.textButton(this, "Share");
        // Always present, never hidden: showing it after the first report
        // would shift Report sideways under the finger of the reader who just
        // used it. With no file yet it only says so on the status line.
        shareButton.setOnClickListener(v -> shareReports());
        LinearLayout.LayoutParams shareParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shareParams.leftMargin = Ui.dp(this, 4);
        bookRow.addView(shareButton, shareParams);

        deleteButton = Ui.textButton(this, "Delete");
        // Destructive, so it carries the error colour even at micro size.
        deleteButton.setTextColor(Ui.ERROR);
        // Only meaningful once a local copy exists; shown by begin().
        deleteButton.setVisibility(View.GONE);
        deleteButton.setOnClickListener(v -> confirmDelete());
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        deleteParams.leftMargin = Ui.dp(this, 4);
        bookRow.addView(deleteButton, deleteParams);

        root.addView(bookRow);

        // Informational only: page and current pace. The rate control is a
        // visible chip beside Play, so nothing on this line is tappable and the
        // reader never has to discover a control by spotting an underline.
        metaLabel = Ui.micro(this, "");
        metaLabel.setPadding(pad, 0, pad, Ui.dp(this, 6));
        root.addView(metaLabel);

        // The sentence is the hero: a full-height card with the reading text
        // at body size, well inside the edges, so the eye lands there first.
        LinearLayout sentenceCard = Ui.card(this, 18);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        cardParams.setMargins(pad, 0, pad, Ui.dp(this, Ui.GAP));
        root.addView(sentenceCard, cardParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        sentenceLabel = Ui.hero(this, "");
        sentenceLabel.setPadding(Ui.dp(this, 20), Ui.dp(this, 20),
                Ui.dp(this, 20), Ui.dp(this, 20));
        scroll.addView(sentenceLabel, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sentenceCard.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // The status line explains a cued position; Start over sits beside it
        // as the other half of that choice, without adding a row of its own.
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(pad, 0, pad, statusBottom);

        statusLabel = Ui.body(this, "");
        statusLabel.setTextColor(Ui.MUTED);
        statusRow.addView(statusLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        startOverButton = Ui.textButton(this, "Start over");
        startOverButton.setVisibility(View.GONE);
        startOverButton.setOnClickListener(v -> startOver());
        statusRow.addView(startOverButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(statusRow);

        // A page the audiobook text does not contain is a recoverable state,
        // not a dead end: pause, show why, and let the reader choose between
        // losing the page (Skip) and trying the same page again (Re-sync).
        missArea = new LinearLayout(this);
        missArea.setOrientation(LinearLayout.HORIZONTAL);
        missArea.setVisibility(View.GONE);

        skipButton = Ui.secondaryButton(this, "Skip page");
        skipButton.setOnClickListener(v -> skipMissedPage());
        resyncButton = Ui.primaryButton(this, "Re-sync");
        resyncButton.setOnClickListener(v -> resyncMissedPage());

        LinearLayout.LayoutParams skipParams = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 48), 1f);
        missArea.addView(skipButton, skipParams);
        LinearLayout.LayoutParams resyncParams = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 48), 1f);
        resyncParams.leftMargin = Ui.dp(this, Ui.GAP);
        missArea.addView(resyncButton, resyncParams);

        LinearLayout.LayoutParams missParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        missParams.setMargins(pad, 0, pad, Ui.dp(this, Ui.GAP));
        root.addView(missArea, missParams);

        // Shown only when the audiobook is not on this phone: one primary
        // action (Download, then Retry after a failure) and the transfer bar.
        downloadArea = new LinearLayout(this);
        downloadArea.setOrientation(LinearLayout.VERTICAL);
        downloadArea.setVisibility(View.GONE);

        downloadButton = Ui.primaryButton(this, "Download");
        downloadButton.setOnClickListener(v -> {
            if (pending != null) {
                startDownload();
            } else {
                // The catalogue was unreachable, so the button only retries it.
                refreshCatalog();
            }
        });
        downloadArea.addView(downloadButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52)));

        // The bar sits on its own card rather than floating on BG: it is a
        // progress readout, not a stray line, and the card gives it an edge.
        LinearLayout barCard = Ui.card(this, 18);
        barCard.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 16));
        barCard.setVisibility(View.GONE);
        downloadCard = barCard;

        downloadBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        downloadBar.setMax(100);
        downloadBar.setVisibility(View.GONE);
        // The platform bar takes the theme's teal accent; tint it to the app's
        // amber and give the track the same hairline colour as the borders.
        downloadBar.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        downloadBar.setProgressBackgroundTintList(ColorStateList.valueOf(Ui.BORDER));
        barCard.addView(downloadBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barParams.topMargin = Ui.dp(this, Ui.GAP);
        downloadArea.addView(barCard, barParams);

        LinearLayout.LayoutParams areaParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        areaParams.setMargins(pad, 0, pad, Ui.dp(this, Ui.GAP));
        root.addView(downloadArea, areaParams);

        // Same two interaction modes as the main screen, sharing its pref:
        // big buttons, or one swipe pad (drag left = next, drag right = prev,
        // tap a half to turn). Fixed height so switching modes does not move
        // the sentence text.
        turnArea = new LinearLayout(this);
        turnArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams turnParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, turnHeight);
        turnParams.setMargins(pad, 0, pad, Ui.dp(this, Ui.GAP));
        root.addView(turnArea, turnParams);

        // Play is the primary action and keeps the accent; the rate is a compact
        // secondary chip beside it, always visible.
        playButton = Ui.primaryButton(this, "Play");
        playButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        playButton.setOnClickListener(v -> togglePlay());

        rateButton = Ui.secondaryButton(this, labelFor(speed));
        rateButton.setOnClickListener(v -> cycleSpeed());

        LinearLayout playRow = new LinearLayout(this);
        playRow.setOrientation(LinearLayout.HORIZONTAL);
        playRow.addView(playButton, new LinearLayout.LayoutParams(
                0, playHeight, 1f));
        LinearLayout.LayoutParams rateParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 88), playHeight);
        rateParams.leftMargin = Ui.dp(this, Ui.GAP);
        playRow.addView(rateButton, rateParams);

        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, playHeight);
        playParams.setMargins(pad, 0, pad, playBottom);
        root.addView(playRow, playParams);

        return root;
    }

    /** Rebuilds the turn surface; called on start, on rotation and on toggle. */
    private void renderTurnArea() {
        if (turnArea == null) {
            return;
        }
        turnArea.removeAllViews();
        if (axisButton != null) {
            axisButton.setText(padVertical ? "Vertical" : "Horizontal");
            // Nothing to turn yet: a lone "Horizontal" over an empty screen
            // reads as an unexplained control.
            axisButton.setVisibility(bookTitle == null || bookTitle.isEmpty()
                    ? View.GONE : View.VISIBLE);
        }

        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        turnArea.addView(
                Ui.actionPad(this, padVertical,
                        () -> turnPage(false),
                        () -> turnPage(true)),
                fill);
    }

    private void toggleAxis() {
        padVertical = !padVertical;
        prefs.edit().putBoolean(KEY_PAD_VERTICAL, padVertical).apply();
        renderTurnArea();
    }

    private void status(String text) {
        statusLabel.setTextColor(Ui.MUTED);
        statusLabel.setText(text == null ? "" : text);
    }

    private void fail(String message) {
        halt();
        errorStatus(message);
        playButton.setText("Play");
        playButton.setEnabled(false);
    }

    private void errorStatus(String message) {
        statusLabel.setTextColor(Ui.ERROR);
        statusLabel.setText(message);
    }

    /**
     * Stops on a local pair that does not match its manifest.
     *
     * <p>Play is disabled rather than falling back to the files on disk: two
     * renders of the same book load without any error and simply narrate the
     * wrong sentences. Delete is offered because re-downloading is the only
     * repair, and without it the folder would be a dead end.
     */
    private void verificationFailed(String title, File dir, String detail) {
        if (released) {
            return;
        }
        bookDir = dir;
        bookTitle = title == null ? "" : title;
        bookLabel.setText(bookTitle);
        fail(detail + "\nThe audiobook is not safe to play. "
                + "Use Delete to remove it, then download it again.");
        deleteButton.setVisibility(View.VISIBLE);
    }

    private void halt() {
        stopPolling();
        clearNetworkError();
        setKeepScreenOn(false);
        if (startOverButton != null) {
            startOverButton.setVisibility(View.GONE);
        }
        if (player != null) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
                // player not in a state that can pause
            }
        }
        updatePlaybackState();
    }

    /**
     * Stops for a real, repeatable failure: the page turn itself is broken, so
     * retrying forever would only hide it.
     */
    private void haltWithError(String message) {
        halt();
        statusLabel.setTextColor(Ui.ERROR);
        statusLabel.setText(message);
        playButton.setText("Play");
        playButton.setEnabled(false);
    }

    /** A warning that needs attention but does not stop playback. */
    private void warnStatus(String message) {
        statusLabel.setTextColor(Ui.ACCENT);
        statusLabel.setText(message);
    }

    /**
     * Authentication is the one failure with no useful retry.
     *
     * <p>The page loops, the heartbeat and the re-anchor timer all stop here.
     * Retrying would mean up to three failed turns plus a re-anchor and a
     * heartbeat every few seconds against a device that has already said no,
     * which is exactly the retry storm the failure path has to avoid.
     */
    private boolean haltIfAuthFailure(IOException e) {
        if (!Protocol.isAuthFailure(e)) {
            return false;
        }
        Log.w(TAG, "read-along: authentication rejected; all polling stopped");
        haltWithError(Protocol.AUTH_REJECTED);
        return true;
    }

    // ------------------------------------------------------------ page misses

    /**
     * Handles a page the audiobook text does not contain.
     *
     * <p>This used to call {@link #fail(String)}, which disabled Play and
     * abandoned the session at the first unmatched page. A page that is mostly
     * images, a heading the narrator skipped, or a text difference between two
     * editions is local damage, not a reason to stop the book. The screen
     * pauses, keeps its controls alive, and offers Skip or Re-sync.
     */
    private void enterMiss(PageText page, boolean again) {
        if (released || page == null) {
            return;
        }
        missedPage = page;
        skipActive = false;
        turning = false;
        awaitingText = false;
        // A miss is not a transport failure: the device answered fine. Counting
        // it towards MAX_FAILURES would stop the book for the wrong reason.
        failures = 0;
        clearNetworkError();
        stopPolling();
        if (player != null && playing()) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
                // already stopped
            }
        }
        playButton.setText("Play");
        // Play would restart the audio under a page we cannot sync to. Skip and
        // Re-sync are the two actions that can resolve this state.
        playButton.setEnabled(false);
        if (startOverButton != null) {
            startOverButton.setVisibility(View.GONE);
        }
        // Stay lit: Re-sync needs the network, and the screen going off is what
        // blocks it on the devices this app runs on.
        setKeepScreenOn(true);
        updatePlaybackState();
        showMiss(page, again);
    }

    private void showMiss(PageText page, boolean again) {
        if (missArea == null) {
            return;
        }
        missArea.setVisibility(View.VISIBLE);
        // The miss panel and the turn pad compete for the little vertical
        // space landscape has; Skip and Re-sync are the only actions that can
        // resolve this state, so the pad steps aside while they are shown.
        if (turnArea != null) {
            turnArea.setVisibility(View.GONE);
        }
        skipButton.setEnabled(true);
        resyncButton.setEnabled(true);
        skipButton.setText("Skip page");
        resyncButton.setText("Re-sync");

        StringBuilder message = new StringBuilder();
        message.append("Page ").append(page.page);
        message.append(again
                ? " is still not in the audiobook text."
                : " is not in the audiobook text.");
        if (lastPage >= 0 && lastPage != page.page) {
            message.append(" Last synced page: ").append(lastPage).append('.');
        }
        String preview = preview(page.text);
        message.append("\n\u201c").append(preview).append("\u201d");
        if (editionMismatch) {
            message.append("\nThis audiobook is from a different edition, so some pages may not line up.");
        }
        warnStatus(message.toString());
    }

    /** Leaves the miss state; safe to call when it was never entered. */
    private void hideMiss() {
        missedPage = null;
        if (missArea != null) {
            missArea.setVisibility(View.GONE);
        }
        if (turnArea != null) {
            turnArea.setVisibility(View.VISIBLE);
        }
        playButton.setEnabled(true);
    }

    /**
     * First ~60 characters of the page, whitespace collapsed. The point is to
     * make the cause visible: a heading, an image caption, or prose that
     * clearly came from another edition.
     */
    private static String preview(String text) {
        if (text == null) {
            return "(no text on this page)";
        }
        String flat = text.trim().replaceAll("\\s+", " ");
        if (flat.isEmpty()) {
            return "(no text on this page)";
        }
        return flat.length() <= 60 ? flat : flat.substring(0, 60) + "\u2026";
    }

    /**
     * Skips the unusable page and keeps the book moving.
     *
     * <p>The audio resumes at the closest unit to where the last placed page
     * ended: {@code lastUnit + 1}, or — when no page has been placed yet — the
     * unit at the Kindle's page fraction. Only one unit is scheduled before the
     * next page turn, so the bad page costs one page of narration rather than
     * the rest of the book.
     */
    private void skipMissedPage() {
        if (missedPage == null || turning || released || matcher == null || alignment == null) {
            return;
        }
        final PageText page = missedPage;
        int resume = resumeUnit(page);
        if (resume < 0 || resume >= matcher.unitCount()) {
            hideMiss();
            playButton.setText("Play");
            playButton.setEnabled(false);
            status("Skipped page " + page.page + ". End of the audiobook.");
            updatePlaybackState();
            return;
        }

        hideMiss();
        skipActive = true;
        startUnit = resume;
        endUnit = resume;
        heardStart = true;
        long targetMs = alignment.units.get(resume).startMs();
        seekAt = SystemClock.elapsedRealtime();
        if (player != null) {
            player.seekTo((int) Math.min(Integer.MAX_VALUE, Math.max(0, targetMs)));
            try {
                player.start();
            } catch (IllegalStateException e) {
                skipActive = false;
                fail("Playback failed: " + e.getMessage());
                return;
            }
            applySpeed();
        }
        playButton.setText("Pause");
        playButton.setEnabled(true);
        setKeepScreenOn(true);
        status("Skipped page " + page.page
                + " \u2014 playing on. The next page turn will re-sync.");
        updatePlaybackState();
        updateSentence(targetMs);
        startPolling();
    }

    /**
     * Where to resume after a bad page.
     *
     * <p>{@code endUnit + 1} is exact when a previous page was placed. Before
     * the first placement there is no last unit; the Kindle's page fraction is
     * the next best hint, so a book opened mid-way does not start from unit 0.
     */
    private int resumeUnit(PageText page) {
        if (endUnit >= 0) {
            // May equal unitCount: skipMissedPage reports the end of the book
            // instead of wrapping around to an earlier unit.
            return endUnit + 1;
        }
        if (page != null && page.pages > 0 && page.page > 0
                && !alignment.units.isEmpty()) {
            double fraction = Math.min(1.0, (double) page.page / page.pages);
            long span = alignment.units.get(alignment.units.size() - 1).endMs();
            long target = Math.round(span * fraction);
            int at = alignment.unitAt(target);
            if (at >= 0) {
                return Math.min(matcher.unitCount() - 1, at);
            }
        }
        return 0;
    }

    /**
     * Re-reads the page text and retries the match without moving the Kindle.
     * The device often settles on a text page a moment after a turn.
     */
    private void resyncMissedPage() {
        if (missedPage == null || turning || released || matcher == null) {
            return;
        }
        final PageText failed = missedPage;
        turning = true;
        skipActive = false;
        skipButton.setEnabled(false);
        resyncButton.setEnabled(false);
        resyncButton.setText("Re-syncing...");
        status("Re-reading page " + failed.page + "...");
        net.execute(() -> {
            PageText page;
            try {
                page = KindleClient.pageText(host);
            } catch (IOException e) {
                ui.post(() -> onResyncFailed(e));
                return;
            }
            PageMatcher.Range range = matcher.locateRange(page.text);
            ui.post(() -> onResynced(page, range));
        });
    }

    private void onResynced(PageText page, PageMatcher.Range range) {
        turning = false;
        if (released) {
            return;
        }
        if (range == null) {
            enterMiss(page, true);
            return;
        }
        hideMiss();
        skipActive = false;
        status(pageStatus(page, range) + " \u2014 resuming.");
        logCorrection("resync", page, range);
        applyRange(page, range, true);
        notePlacement();
        play();
    }

    private void onResyncFailed(IOException e) {
        turning = false;
        if (released) {
            return;
        }
        skipButton.setEnabled(true);
        resyncButton.setEnabled(true);
        resyncButton.setText("Re-sync");
        // Deliberately not counted towards MAX_FAILURES: the reader can press
        // the button again, and the miss itself is still recoverable.
        errorStatus("Re-sync failed: " + e.getMessage()
                + ". The page is still paused.");
    }

    /** The status line for a placed page, naming an approximate match. */
    private String pageStatus(PageText page, PageMatcher.Range range) {
        return "Page " + page.page + " / " + page.pages
                + (range.approximate ? " (matched approximately)" : "");
    }

    /**
     * The phone is the remote and the speaker here, so the screen is meant to
     * stay lit: Android — and MIUI in particular — blocks UDP sends once the
     * app is no longer foreground, which stops the page turns.
     */
    private void setKeepScreenOn(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // -------------------------------------------------------------- reports

    /**
     * Files the sentence being spoken, without touching the transport.
     *
     * <p>The player is read here, on the main thread, exactly like every other
     * transport read, and only a snapshot leaves the thread. Writing a few
     * hundred bytes is a local operation on the same single worker the Kindle
     * calls use, so playback never waits for it and two reports can never
     * interleave in the file.
     */
    private void reportSentence() {
        if (alignment == null || alignment.units.isEmpty() || bookDir == null) {
            return;
        }
        int at = position();
        if (at < 0) {
            // No player yet (or it was released): there is no spoken sentence.
            status("Nothing is cued to report yet.");
            return;
        }
        int index = alignment.unitAt(at);
        AudiobookAlignment.Unit unit = alignment.units.get(index);
        final SentenceReport.Mark mark = new SentenceReport.Mark(index,
                unit.chapter, unit.paragraph, alignment.sentenceOrdinal(index), unit.text);
        final File dir = bookDir;
        final String title = bookTitle;
        // The tap's time, not the worker's: a queued Kindle request must not
        // make the report look minutes older than it is.
        final long now = System.currentTimeMillis();
        net.execute(() -> {
            try {
                int count = SentenceReport.record(dir, title, mark, now);
                ui.post(() -> onSentenceReported(count));
            } catch (IOException e) {
                Log.w(TAG, "reports: " + e.getMessage());
                ui.post(() -> status("Could not save the report: " + e.getMessage()));
            }
        });
    }

    /** Confirms the save on the status line; playback keeps running. */
    private void onSentenceReported(int count) {
        if (released) {
            return;
        }
        status(count <= 1
                ? "Report saved."
                : "Report saved (" + count + " reports for this sentence).");
    }

    /**
     * Offers the reports file to another app.
     *
     * <p>Sharing is the export: the file itself is the artifact, and the render
     * host pulls it from wherever it lands. There is no upload to fail, so this
     * works offline and cannot block playback.
     */
    private void shareReports() {
        if (bookDir == null) {
            return;
        }
        File file = SentenceReport.fileFor(bookDir);
        if (!file.isFile()) {
            status("No reports saved for this book yet.");
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", file);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("application/json")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "PageTurner reports: " + bookTitle);
            // The clip data carries the same URI for receivers that look there
            // instead of at EXTRA_STREAM; the grant makes it readable without
            // exporting the provider.
            send.setClipData(ClipData.newRawUri("reports", uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "Share reports");
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (ActivityNotFoundException e) {
            status("No app can take the reports file.");
        } catch (IllegalArgumentException e) {
            // The provider rejects a path outside its declared roots. That is a
            // bug in this app, and saying so beats a crash.
            status("Cannot share the reports file: " + e.getMessage());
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
                if (slug.isEmpty()) {
                    // The folder is named after the slug, so an empty one would
                    // point the download at the whole audiobooks directory.
                    ui.post(() -> fail("Cannot read a file name from the open book: "
                            + state.book));
                    return;
                }
                File dir = new File(getFilesDir(), "audiobooks" + File.separator + slug);
                File alignmentFile = new File(dir, "alignment.json");
                File audioFile = new File(dir, "audio.m4b");
                if (!alignmentFile.isFile() || !audioFile.isFile()) {
                    // Not a dead end any more: the lab may have published this
                    // book, and the phone can pull it from the catalogue.
                    ui.post(() -> showDownload(slug, state.title(), dir));
                    return;
                }

                // Verify before parsing anything. A pair that does not match its
                // manifest is not a book with odd timings, it is another
                // render's audio, and nothing below can repair that. An older
                // publication has no manifest, and verifyOnce returns null
                // without error, which is exactly the old behaviour.
                try {
                    AudiobookManifest.verifyOnce(dir, new File(dir, AudiobookManifest.FILE));
                } catch (IOException e) {
                    ui.post(() -> verificationFailed(state.title(), dir, e.getMessage()));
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
                    // Alignment present but audio gone: same download state, and
                    // downloading again overwrites both files.
                    ui.post(() -> showDownload(slug, state.title(), dir));
                    return;
                }

                PageMatcher built = PageMatcher.of(loaded.texts());
                PageText page = KindleClient.pageText(host);
                String editionWarning = EditionWarning.check(loaded, state.book, page.text);

                // Read the cached reading position on this worker: the start
                // decision has to be made before the first frame is painted,
                // and the cache is one small local file, not a network call.
                //
                // The saved percentage is a position in the text while the
                // alignment is indexed by time, and narration pace is not
                // uniform. Locate the visible page in the whole stream and
                // prefer it; the percentage stays as the labelled fallback.
                ProgressEntry saved = savedProgress(state.book);
                int percent = saved == null || saved.finished
                        ? 0 : Math.min(100, saved.percent);
                int fallbackUnit = 0;
                if (percent > 0) {
                    fallbackUnit = Resume.startUnit(percent, false,
                            loaded.startTimesMs(), loaded.endTimesMs(),
                            loaded.paragraphKeys());
                    if (fallbackUnit == Resume.NO_UNIT) {
                        fallbackUnit = 0;
                        percent = 0;
                    }
                }
                ResumeLocator.Placement placement = ResumeLocator.place(
                        built, page.text, true,
                        !EditionWarning.titleDiffers(loaded.title, state.book),
                        page.page, fallbackUnit, percent);
                ui.post(() -> begin(loaded, built, audio, page, placement,
                        editionWarning));
            } catch (IOException e) {
                ui.post(() -> fail("Kindle at " + host + ": " + e.getMessage()));
            }
        });
    }

    /**
     * The saved position of the open book, or {@code null} when the library
     * cache has none.
     *
     * <p>Progress lives in the library cache the library screen already
     * maintains; reading it here avoids a second CWA request and keeps working
     * offline. The book identity is the same slug the audiobook folder uses,
     * so the entry that matches is also the entry for this audio.
     */
    private ProgressEntry savedProgress(String book) {
        String slug = PageMatcher.slugFor(book);
        if (slug.isEmpty()) {
            return null;
        }
        // Progress belongs to the active catalogue backend; only its cache
        // carries the positions the library screen refreshed.
        String key = LibraryBackend.activeKey(prefs);
        LibraryCache.State cache = LibraryCache.read(getFilesDir(), key);
        if (cache == null || cache.progress == null) {
            return null;
        }
        for (ProgressEntry entry : cache.progress) {
            if (slug.equals(PageMatcher.slugFor(entry.name))) {
                return entry;
            }
        }
        return null;
    }

    private void begin(AudiobookAlignment loaded, PageMatcher built, File audio,
                       PageText page, ResumeLocator.Placement placement,
                       String editionWarning) {
        if (released) {
            return;
        }
        PageMatcher.Range range = placement.pageMatch;
        ResumeLocator.Start start = placement.start;
        alignment = loaded;
        matcher = built;
        bookTitle = loaded.title;
        editionMismatch = editionWarning != null;
        renderTurnArea();
        // A session is really starting now; re-register in case the plugin was
        // restarted after this screen opened.
        announceSeekChannel();
        bookDir = audio.getParentFile();
        bookLabel.setText(loaded.title);
        setPage(page.page, page.pages);
        playButton.setEnabled(true);
        // A local copy exists now, so it can be deleted to free space.
        deleteButton.setVisibility(View.VISIBLE);
        reportButton.setEnabled(true);
        downloadArea.setVisibility(View.GONE);

        // The player is built even when the page cannot be placed: Skip and
        // Re-sync both need it, and a miss is now recoverable.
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

        if (range == null) {
            enterMiss(page, false);
            return;
        }

        // The Kindle page still owns the range that turns when; the saved
        // reading position owns where the listener starts. applyRange sets the
        // range, then the seek below cues the chosen unit without playing.
        applyRange(page, range, true);

        // When the page was located, applyRange already seeked to the page's
        // first character (the range carries the fraction); reusing that target
        // keeps the start on the exact word instead of replaying the sentence.
        long startMs = start.located()
                ? seekTargetMs(range)
                : loaded.units.get(start.unit).startMs();
        player.seekTo((int) Math.min(Integer.MAX_VALUE, Math.max(0, startMs)));
        seekAt = SystemClock.elapsedRealtime();
        heardStart = false;
        updateSentence(startMs);
        updatePlaybackState();
        Log.i(TAG, "read-along: start unit=" + start.unit
                + " source=" + start.source
                + " page=" + page.page
                + " percent=" + (start.percent > 0 ? start.percent : "none")
                + " confidence=" + (start.located() ? confidence(range) : "0.00")
                + " reason=" + start.reason);

        if (start.resumable()) {
            // The label is the reason the audio will not begin at unit zero.
            playButton.setText(start.label());
            startOverButton.setVisibility(View.VISIBLE);
            String message = start.status();
            if (editionWarning != null) {
                warnStatus(message + "\n" + editionWarning);
            } else {
                status(message);
            }
        } else {
            playButton.setText("Play");
            startOverButton.setVisibility(View.GONE);
            if (editionWarning != null) {
                warnStatus(editionWarning);
            } else {
                status(pageStatus(page, range));
            }
        }
    }

    // ------------------------------------------------------------- download

    /**
     * Puts the screen into the download state for a book whose files are not on
     * this phone, then asks the lab whether it has them.
     */
    private void showDownload(String slug, String title, File dir) {
        if (released) {
            return;
        }
        releasePlayer();
        this.slug = slug;
        bookTitle = title;
        renderTurnArea();
        bookDir = dir;
        deleteButton.setVisibility(View.GONE);
        reportButton.setEnabled(false);
        downloadArea.setVisibility(View.VISIBLE);
        showBar(false);
        bookLabel.setText(title);
        pageText = "";
        updateMeta();
        sentenceLabel.setText("");
        playButton.setText("Play");
        playButton.setEnabled(false);
        startOverButton.setVisibility(View.GONE);
        refreshCatalog();
    }

    /**
     * The transfer bar and its card are one visual unit, so they are toggled
     * together; showing the card alone would leave an empty panel on screen.
     */
    private void showBar(boolean visible) {
        downloadBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        downloadCard.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** Reads the lab's index and resolves the current book's slug in it. */
    private void refreshCatalog() {
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");
        downloading = false;
        pending = null;
        downloadButton.setText("Checking the catalog...");
        styleDownloadButton(true);
        downloadButton.setEnabled(false);
        showBar(false);
        status("Checking the audiobook catalog...");
        net.execute(() -> {
            List<AudiobookCatalog.Entry> books;
            try {
                books = AudiobookCatalog.fetch(cwaUrl, cfId, cfSecret);
            } catch (IOException e) {
                final String detail = e.getMessage();
                ui.post(() -> catalogFailed(detail));
                return;
            }
            AudiobookCatalog.Entry found = null;
            for (AudiobookCatalog.Entry entry : books) {
                if (entry.slug.equals(slug)) {
                    found = entry;
                    break;
                }
            }
            final AudiobookCatalog.Entry match = found;
            ui.post(() -> onCatalog(match));
        });
    }

    private void onCatalog(AudiobookCatalog.Entry entry) {
        if (released) {
            return;
        }
        if (entry == null) {
            // A button that cannot work is worse than a plain answer, and the
            // slug is what the operator has to type into the publish command.
            pending = null;
            downloadButton.setVisibility(View.GONE);
            errorStatus("No audiobook is published for this book (slug " + slug
                    + ") yet. Publish it from the lab, then reopen this screen.");
            return;
        }
        pending = entry;
        downloadButton.setVisibility(View.VISIBLE);
        styleDownloadButton(true);
        downloadButton.setText(entry.megabytes() > 0
                ? "Download (" + entry.megabytes() + " MB)"
                : "Download");
        downloadButton.setEnabled(true);
        String voices = entry.renders.size() > 1
                ? " " + entry.renders.size() + " voices available."
                : "";
        status("Not on this phone yet"
                + (entry.bytes > 0 ? " (" + mbLabel(entry.bytes) + ")" : "") + "."
                + voices);
    }

    /**
     * Download/Retry share one button, but only one of them may be the accent:
     * Play is the primary action of this screen, so a failed catalog lookup
     * demotes the retry to a secondary surface.
     */
    private void styleDownloadButton(boolean primary) {
        downloadButton.setBackground(
                primary ? Ui.primarySurface(this) : Ui.secondarySurface(this));
        downloadButton.setTextColor(primary ? Ui.ACCENT_INK : Ui.TEXT);
    }

    private void catalogFailed(String detail) {
        if (released) {
            return;
        }
        pending = null;
        downloadButton.setVisibility(View.VISIBLE);
        downloadButton.setText("Retry");
        styleDownloadButton(false);
        styleDownloadButton(false);
        downloadButton.setEnabled(true);
        errorStatus("Cannot reach the audiobook catalog: " + detail);
    }

    private void startDownload() {
        final AudiobookCatalog.Entry entry = pending;
        if (entry == null || downloading) {
            return;
        }
        if (entry.renders.size() > 1) {
            showRenderChooser(entry);
            return;
        }
        downloadRender(entry.current());
    }

    /**
     * Offers the retained renders of a book.
     *
     * <p>The current render is listed first and named as such, so the reader
     * who just wants the book is one tap away and the extra choice is only
     * visible when the lab actually kept more than one take.
     */
    private void showRenderChooser(AudiobookCatalog.Entry entry) {
        final List<AudiobookCatalog.Render> renders = new ArrayList<>(entry.renders);
        renders.sort((a, b) -> Boolean.compare(b.current, a.current));
        String[] labels = new String[renders.size()];
        for (int i = 0; i < renders.size(); i++) {
            labels[i] = renders.get(i).label();
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose a voice")
                .setItems(labels, (dialog, which) -> downloadRender(renders.get(which)))
                // The default is a real action, not just the first row: a
                // reader who does not care about voices never has to work out
                // which entry is the one the book is published as.
                .setPositiveButton("Download current",
                        (dialog, which) -> downloadRender(entry.current()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Starts the transfer for one render.
     *
     * <p>The current render is fetched from the slug root, the place older
     * publications have always served. An alternate is fetched from its own
     * directory, so choosing a voice cannot race a republish of the current
     * one.
     */
    private void downloadRender(AudiobookCatalog.Render render) {
        final AudiobookCatalog.Entry entry = pending;
        if (entry == null || downloading) {
            return;
        }
        final String renderId = render == null || render.current ? "" : render.id;
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");
        downloading = true;
        reportedPercent = -2;
        downloadButton.setEnabled(false);
        showBar(true);
        downloadBar.setIndeterminate(true);
        status("Downloading...");
        net.execute(() -> {
            try {
                AudiobookCatalog.download(cwaUrl, cfId, cfSecret, entry.slug, renderId,
                        bookDir, this::onDownloadProgress);
            } catch (IOException e) {
                final String detail = e.getMessage();
                ui.post(() -> downloadFailed(detail));
                return;
            }
            ui.post(this::downloadFinished);
        });
    }

    /**
     * Runs on the network executor once per chunk.
     *
     * <p>Only a changed whole percent is posted: a 200 MB file arrives in
     * thousands of chunks, and one runnable each would swamp the main thread
     * that is also polling playback.
     */
    private void onDownloadProgress(long done, long total) {
        int percent = total <= 0 ? -1 : (int) Math.min(100, (done * 100) / total);
        if (percent == reportedPercent) {
            return;
        }
        reportedPercent = percent;
        ui.post(() -> showProgress(percent, done, total));
    }

    private void showProgress(int percent, long done, long total) {
        if (released || !downloading) {
            return;
        }
        if (percent < 0) {
            // No Content-Length: a spinner is the only honest answer.
            downloadBar.setIndeterminate(true);
            status("Downloading... " + mbLabel(done) + " so far.");
            return;
        }
        downloadBar.setIndeterminate(false);
        downloadBar.setProgress(percent);
        status("Downloading " + percent + "% (" + mbLabel(done) + " of "
                + mbLabel(total) + ").");
    }

    private void downloadFinished() {
        downloading = false;
        if (released) {
            // The screen went away mid-transfer. The files are on disk and the
            // next visit will find them; touching views here would crash.
            return;
        }
        showBar(false);
        downloadArea.setVisibility(View.GONE);
        downloadButton.setEnabled(true);
        pending = null;
        status("Downloaded. Starting...");
        // Same path a book that was already local takes: re-read the Kindle,
        // load the alignment, start playback.
        load();
    }

    private void downloadFailed(String detail) {
        downloading = false;
        if (released) {
            return;
        }
        showBar(false);
        downloadButton.setVisibility(View.VISIBLE);
        downloadButton.setText("Retry");
        downloadButton.setEnabled(true);
        // pending is kept, so Retry downloads again instead of re-reading the
        // catalogue; the failure is usually the transfer, not the index.
        errorStatus("Download failed: " + detail);
    }

    private void confirmDelete() {
        if (bookDir == null) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete audiobook")
                .setMessage("Removes the downloaded audiobook for "
                        + (bookTitle.isEmpty() ? "this book" : bookTitle)
                        + " from this phone. It can be downloaded again from the lab.")
                .setPositiveButton("Delete", (dialog, which) -> deleteLocal())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Drops the local copy and returns the screen to the download state.
     *
     * <p>Deleting the whole folder rather than individual files means a failed
     * delete cannot leave an audio file without its alignment, which would look
     * like a corrupt download on the next visit.
     */
    private void deleteLocal() {
        final File dir = bookDir;
        if (dir == null) {
            return;
        }
        // Release first: deleting a file the player still holds open can fail
        // on some devices, and the player would then read a truncated file.
        releasePlayer();
        deleteButton.setVisibility(View.GONE);
        downloadArea.setVisibility(View.VISIBLE);
        downloadButton.setVisibility(View.VISIBLE);
        downloadButton.setEnabled(false);
        downloadButton.setText("Checking the catalog...");
        playButton.setEnabled(false);
        status("Deleting...");
        net.execute(() -> {
            final String error = deleteTree(dir);
            ui.post(() -> {
                if (released) {
                    return;
                }
                if (error != null) {
                    errorStatus("Could not delete the audiobook: " + error);
                    deleteButton.setVisibility(View.VISIBLE);
                    downloadArea.setVisibility(View.GONE);
                    return;
                }
                showDownload(dir.getName(), bookTitle, dir);
            });
        });
    }

    /** Deletes a file or a directory tree; returns what failed, or null. */
    private static String deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                String error = deleteTree(child);
                if (error != null) {
                    return error;
                }
            }
        }
        return file.delete() || !file.exists() ? null : "could not delete " + file.getName();
    }

    /**
     * Full teardown of playback, used before deleting the files it reads.
     * Kept separate from {@link #halt()} because it also clears the alignment
     * and the per-page state.
     */
    private void releasePlayer() {
        stopPolling();
        clearNetworkError();
        setKeepScreenOn(false);
        if (player != null) {
            try {
                player.release();
            } catch (IllegalStateException ignored) {
                // already released
            }
            player = null;
        }
        alignment = null;
        matcher = null;
        startUnit = -1;
        endUnit = -1;
        lastPage = -1;
        heardStart = false;
        turning = false;
        awaitingText = false;
        failures = 0;
        missedPage = null;
        skipActive = false;
        editionMismatch = false;
        placements = 0;
        lastBackSeekAt = Long.MIN_VALUE;
        lastBackSeekTarget = -1;
        lastManualSeekAt = Long.MIN_VALUE;
        seekMutedCorrections = 0;
        seekAudioAuthoritative = false;
        // No alignment means no unit index, so Report is meaningless until
        // begin() loads one again. Share stays where it is: moving a control
        // the reader has just used is worse than one that reports "nothing
        // yet".
        if (reportButton != null) {
            reportButton.setEnabled(false);
        }
        if (missArea != null) {
            missArea.setVisibility(View.GONE);
        }
        if (turnArea != null) {
            turnArea.setVisibility(View.VISIBLE);
        }
        updatePlaybackState();
    }

    // -------------------------------------------------------------- playback

    private void togglePlay() {
        if (playing()) {
            pause();
        } else {
            play();
        }
    }

    /**
     * Cues the audiobook at unit zero.
     *
     * <p>A saved percentage is an estimate, so the reader gets the other half
     * of the choice: if the guess is wrong, the start of the book is one tap
     * away. Playback stays wherever it was — paused remains paused — because
     * this is a position change, not a transport command.
     */
    private void startOver() {
        if (released || player == null || alignment == null || alignment.units.isEmpty()) {
            return;
        }
        long startMs = alignment.units.get(0).startMs();
        player.seekTo((int) Math.min(Integer.MAX_VALUE, Math.max(0, startMs)));
        seekAt = SystemClock.elapsedRealtime();
        heardStart = false;
        updateSentence(startMs);
        updatePlaybackState();
        if (!playing()) {
            playButton.setText("Play");
        }
        startOverButton.setVisibility(View.GONE);
        status("Starting from the beginning.");
        Log.i(TAG, "read-along: start over unit=0");
    }

    /**
     * Starts or resumes playback. Shared by the Play button and the transport
     * callback so both leave the session in the same state.
     */
    private void play() {
        if (player == null || released) {
            return;
        }
        if (asleep) {
            // The page cannot turn while the Kindle is in its screensaver;
            // starting the audio anyway would run narration ahead of the page.
            status("Kindle asleep \u2014 page turns paused");
            updatePlaybackState();
            return;
        }
        if (!playButton.isEnabled()) {
            // The screen stopped on purpose (failure cap, end of audiobook) and
            // disabled its Play button. A transport play must not resurrect
            // what the visible control refuses to start.
            updatePlaybackState();
            return;
        }
        if (playing()) {
            setKeepScreenOn(true);
            updatePlaybackState();
            return;
        }
        try {
            player.start();
            // Some devices drop the rate when playback restarts.
            applySpeed();
            playButton.setText("Pause");
            setKeepScreenOn(true);
            startPolling();
        } catch (IllegalStateException e) {
            fail("Playback failed: " + e.getMessage());
            return;
        }
        updatePlaybackState();
    }

    /** Pauses playback. Never turns a page: a pause is not navigation. */
    private void pause() {
        // Playback is what needs the screen awake; a paused reader can let it
        // sleep, and a deliberate pause also ends any blocked-network retry.
        setKeepScreenOn(false);
        clearNetworkError();
        if (player == null || released) {
            return;
        }
        if (!playing()) {
            updatePlaybackState();
            return;
        }
        try {
            player.pause();
        } catch (IllegalStateException e) {
            fail("Playback failed: " + e.getMessage());
            return;
        }
        playButton.setText("Play");
        stopPolling();
        updatePlaybackState();
    }

    private void applyRange(PageText page, PageMatcher.Range range, boolean seek) {
        startUnit = range.firstUnit;
        endUnit = Math.max(range.firstUnit, range.lastUnit);
        lastPage = page.page;
        setPage(page.page, page.pages);

        long startMs = alignment.units.get(startUnit).startMs();

        if (!seek) {
            int position = position();
            // A page we turned ourselves normally starts at the boundary the
            // audio is already sitting on, so seeking would replay words the
            // listener heard. After a Skip, though, the audio can be one page
            // behind the page the Kindle just showed; continuing would narrate
            // the old page under the new one, so that case must seek.
            if (position >= 0 && position + 750 < startMs) {
                seek = true;
            }
        }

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
        // The seek moved the reported position even when the rate did not need
        // re-applying.
        updatePlaybackState();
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

    // ------------------------------------------------------ selection jumps

    /**
     * Opens the listener the plugin pushes selection jumps to.
     *
     * <p>The port is fixed: the plugin learns it from {@code listen}, so it
     * could be ephemeral, and a known port is what lets the emulator forward
     * traffic back into the guest. The outbound client opens a fresh ephemeral
     * socket per request, so the two never collide.
     */
    private void openSeekChannel() {
        UdpSession session = PageTurnApp.session();
        byte[] key = session == null ? null : session.key();
        SeekListener listener = new SeekListener(key, new SeekListener.Handler() {
            @Override
            public void onSeek(SeekListener.Seek push) {
                ui.post(() -> handleSeek(push));
            }

            @Override
            public void onMedia(SeekListener.Media push) {
                ui.post(() -> handleMedia(push));
            }
        });
        if (!listener.start()) {
            return;
        }
        seekListener = listener;
        announceSeekChannel();
    }

    /**
     * Tells the plugin where to push.
     *
     * <p>Repeated when a session actually starts because the plugin keeps the
     * peer in memory: a KOReader restart between opening this screen and
     * loading the audiobook would otherwise leave the device with nowhere to
     * send.
     */
    private void announceSeekChannel() {
        final SeekListener listener = seekListener;
        if (listener == null || !listener.running() || released) {
            return;
        }
        final int port = listener.port();
        net.execute(() -> {
            try {
                String reply = Protocol.send(host, "listen " + port, 3000);
                Log.i(TAG, "read-along: selection channel registered on " + port
                        + " (" + reply + ")");
            } catch (IOException e) {
                // An old plugin answers "error: unknown command" and the device
                // then shows its own "not registered" message on a tap, so this
                // is logged rather than surfaced here.
                Log.w(TAG, "read-along: selection channel not registered: "
                        + e.getMessage());
            }
        });
    }

    /**
     * Handles a selection push on the UI thread.
     *
     * <p>This is a deliberate change of position, so it is not subject to the
     * ±10 unit drift window the automatic re-anchor uses; that window exists to
     * stop repeated phrases from dragging audio across the book. A push still
     * has to clear the shared confidence floor. A push that cannot be placed
     * changes nothing and is logged: a wrong jump is worse than none, and the
     * reader can select again.
     */
    private void handleSeek(SeekListener.Seek push) {
        if (released) {
            return;
        }
        if (turning) {
            // The in-flight turn will place its own page when it lands and would
            // overwrite this jump; dropping is honest and one tap away.
            Log.i(TAG, "read-along: seek ignored while a page change is in flight");
            return;
        }
        final PageMatcher active = matcher;
        final AudiobookAlignment current = alignment;
        if (active == null || current == null || player == null) {
            Log.i(TAG, "read-along: seek ignored; no audiobook loaded");
            return;
        }
        int at = position();
        int audioUnit = at < 0 ? -1 : current.unitAt(at);
        // The XPointers identify the selection's page. When this screen holds
        // that page's unit range, it is the strongest tie-break; otherwise the
        // spoken unit is the nearest honest anchor.
        final int anchor = PassageLocator.anchor(push.page, lastPage, startUnit, audioUnit);
        Log.i(TAG, "read-along: seek received page=" + push.page
                + " anchor=" + anchor + " chars=" + push.text.length());
        net.execute(() -> {
            PageMatcher.Range match = PassageLocator.locate(active, push.text, anchor);
            ui.post(() -> onSeekLocated(push, match, current, anchor));
        });
    }

    /**
     * Handles a playback command on the UI thread.
     *
     * <p>The plugin sends explicit play/pause rather than a toggle, so a lost
     * datagram cannot leave the two sides disagreeing about the transport.
     * These are the same methods as the on-screen transport and the MediaSession
     * callbacks, including their asleep and disabled-state guards.
     */
    private void handleMedia(SeekListener.Media push) {
        if (released || player == null) {
            return;
        }
        if ("play".equals(push.action)) {
            Log.i(TAG, "read-along: phone play requested by Kindle");
            play();
        } else if ("pause".equals(push.action)) {
            Log.i(TAG, "read-along: phone pause requested by Kindle");
            pause();
        }
    }

    private void onSeekLocated(SeekListener.Seek push, PageMatcher.Range match,
                               AudiobookAlignment current, int anchor) {
        if (released || alignment != current || player == null) {
            return;
        }
        if (match == null) {
            Log.i(TAG, "read-along: seek no match page=" + push.page
                    + " anchor=" + anchor + " text=" + preview(push.text));
            return;
        }
        hideMiss();
        skipActive = false;
        startUnit = match.firstUnit;
        endUnit = Math.max(match.firstUnit, match.lastUnit);
        if (push.page > 0) {
            lastPage = push.page;
            if (pageCount > 0) {
                setPage(push.page, pageCount);
            }
        }
        long targetMs = seekTargetMs(match);
        heardStart = false;
        seekAt = SystemClock.elapsedRealtime();
        try {
            player.seekTo((int) Math.min(Integer.MAX_VALUE, Math.max(0, targetMs)));
            if (!playing()) {
                player.start();
            }
            applySpeed();
        } catch (IllegalStateException e) {
            fail("Playback failed: " + e.getMessage());
            return;
        }
        playButton.setText("Pause");
        playButton.setEnabled(true);
        setKeepScreenOn(true);
        updateSentence(targetMs);
        updatePlaybackState();
        // Naming the matched sentence is the point: a wrong jump the reader can
        // see beats a jump that happens mysteriously.
        status("Jumped to \u201c"
                + preview(current.units.get(match.firstUnit).text) + "\u201d.");
        notePlacement();
        noteManualSeek();
        startPolling();
        Log.i(TAG, "read-along: seek unit=" + match.firstUnit + "-" + match.lastUnit
                + " page=" + push.page + " confidence=" + confidence(match)
                + " anchor=" + anchor
                + (match.approximate ? " approximate=true" : ""));
        // A seek is one sentence; the page is a screenful. Holding the
        // sentence as the page range made the turn loop advance six seconds
        // later and skip the rest of the page, so the page is re-read and its
        // range adopted before that can happen.
        reconcileSeekPage(match);
    }

    /** Records a deliberate seek, arming the short automatic-correction mute. */
    private void noteManualSeek() {
        lastManualSeekAt = SystemClock.elapsedRealtime();
        seekMutedCorrections = 0;
        seekAudioAuthoritative = false;
    }

    /**
     * Re-reads the displayed page so the seek is reconciled with it.
     *
     * <p>This never moves the audio: the seek already did. The read only
     * decides which range the session holds. A page that contains the sought
     * unit is the normal case and its whole range replaces the selection's; a
     * page that does not contain it is a cross-page selection or an edition
     * mismatch, and then the seek stays authoritative and the page follows the
     * audio. Failure to read leaves the selection range in place: the seek
     * worked, and this read is a refinement.
     */
    private void reconcileSeekPage(PageMatcher.Range match) {
        final PageMatcher active = matcher;
        if (released || active == null || active != matcher || turning) {
            return;
        }
        final int from = Reanchor.seekWindowFrom(match.firstUnit);
        final int to = Reanchor.seekWindowTo(match.lastUnit, active.unitCount());
        if (to < from) {
            return;
        }
        turning = true;
        net.execute(() -> {
            PageText page;
            try {
                page = KindleClient.pageText(host);
            } catch (IOException e) {
                ui.post(() -> onSeekPageFailed(e));
                return;
            }
            PageMatcher.Range pageRange = active.locateRange(page.text, from, to);
            ui.post(() -> onSeekPage(page, pageRange, match, active, from, to));
        });
    }

    private void onSeekPage(PageText page, PageMatcher.Range pageRange,
                            PageMatcher.Range sought, PageMatcher active,
                            int from, int to) {
        turning = false;
        if (released || matcher != active) {
            return;
        }
        Reanchor.SeekPlacement placement = Reanchor.placeSeek(
                sought.firstUnit, sought.lastUnit, pageRange, active.unitCount());
        startUnit = placement.firstUnit;
        endUnit = placement.lastUnit;
        // A page that disagrees with the seek is the one case where the audio
        // must not be corrected back to it. A page that could not be placed is
        // no evidence, so it relies on the time window alone.
        seekAudioAuthoritative = placement.audioAuthoritative() && pageRange != null;
        if (page.page > 0) {
            lastPage = page.page;
            if (page.pages > 0) {
                setPage(page.page, page.pages);
            }
        }
        Log.i(TAG, "read-along: seek page fit=" + placement.fit
                + " unit=" + startUnit + "-" + endUnit
                + " page=" + page.page + "/" + page.pages
                + " pageUnit=" + (pageRange == null ? "none"
                        : pageRange.firstUnit + "-" + pageRange.lastUnit)
                + " confidence=" + (pageRange == null ? "0.00" : confidence(pageRange))
                + " authoritative=" + seekAudioAuthoritative
                + " window=" + from + "-" + to
                + " reason=" + placement.reason);
    }

    private void onSeekPageFailed(IOException e) {
        turning = false;
        if (released) {
            return;
        }
        Log.i(TAG, "read-along: seek page read failed (" + e.getMessage()
                + "); selection range stays the page range");
    }

    private long sinceManualSeekMs() {
        if (lastManualSeekAt == Long.MIN_VALUE) {
            return -1;
        }
        return SystemClock.elapsedRealtime() - lastManualSeekAt;
    }

    /**
     * Whether an automatic correction must be skipped because of a manual seek.
     *
     * <p>Two guards, deliberately separate. A seek that landed outside the
     * displayed page makes the audio authoritative until a page contains it, so
     * that one is not a window. Every other seek only mutes the first automatic
     * correction for {@link Reanchor#SEEK_SUPPRESS_MS}; the re-anchor path for
     * genuine drift is live again immediately afterwards.
     */
    private boolean muteCorrection(String source, PageText page, PageMatcher.Range range,
                                   int audioUnit, Reanchor.Decision decision) {
        long since = sinceManualSeekMs();
        Log.d(TAG, "read-along: correction gate source=" + source
                + " audioUnit=" + audioUnit
                + " authoritative=" + seekAudioAuthoritative
                + " sinceSeek=" + since
                + " muted=" + seekMutedCorrections);
        if (seekAudioAuthoritative) {
            Log.i(TAG, "read-along: correction muted source=" + source
                    + " reason=seek wins: audioUnit=" + audioUnit
                    + " outside displayed page"
                    + " unit=" + range.firstUnit + "-" + range.lastUnit
                    + " page=" + page.page + "/" + page.pages);
            return true;
        }
        if (!Reanchor.muteCorrection(since, seekMutedCorrections)) {
            return false;
        }
        seekMutedCorrections++;
        Log.i(TAG, "read-along: correction muted source=" + source
                + " reason=manual seek " + since + " ms ago"
                + " would " + decision.action
                + " to unit=" + decision.targetUnit + "-" + decision.targetLastUnit
                + " page=" + page.page + "/" + page.pages);
        return true;
    }

    private void startPolling() {
        polling = true;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(pageCheck);
        ui.removeCallbacks(reanchorCheck);
        ui.postDelayed(poll, POLL_MS);
        ui.postDelayed(pageCheck, PAGE_CHECK_MS);
        ui.postDelayed(reanchorCheck, REANCHOR_MS);
        // The heartbeat is its own slow loop: page checks and text
        // re-anchoring can stop and start without moving it.
        heartbeatActive = !heartbeatUnsupported;
        ui.removeCallbacks(heartbeat);
        if (heartbeatActive) {
            ui.postDelayed(heartbeat, HEARTBEAT_MS);
        }
    }

    private void stopPolling() {
        polling = false;
        heartbeatActive = false;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(pageCheck);
        ui.removeCallbacks(reanchorCheck);
        ui.removeCallbacks(heartbeat);
    }

    // ------------------------------------------------------ network blocked

    /**
     * Handles a failure the phone caused, not the page turn.
     *
     * <p>{@code EPERM} on {@code sendto} is Android/MIUI refusing network
     * access once the app is not foreground. Three of those used to count as a
     * broken page turn and stop the screen, which is the failure this retry
     * exists to prevent. Audio is paused meanwhile: it must not run a minute
     * ahead of a page that cannot turn, and it resumes by itself when the
     * network comes back.
     */
    private void enterNetworkBlock(String detail) {
        if (netBlocked) {
            netFailures++;
        } else {
            netBlocked = true;
            netFailures = 0;
            // The page text the loop was waiting for is re-read by the retry,
            // so a pending fetch would only race it.
            awaitingText = false;
            resumeAfterBlock = playing();
            if (resumeAfterBlock && player != null) {
                try {
                    player.pause();
                } catch (IllegalStateException ignored) {
                    // already stopped
                }
                playButton.setText("Play");
                updatePlaybackState();
            }
            // The flag stays set while retrying: switching the screen off is
            // exactly what blocked the network, so recovery depends on it.
            setKeepScreenOn(true);
        }
        long delay = NET_BACKOFF_MS[Math.min(netFailures, NET_BACKOFF_MS.length - 1)];
        Log.w(TAG, "read-along: network blocked (" + detail + "); retrying in " + delay + " ms");
        errorStatus("Network blocked while the screen was off \u2014 retrying in "
                + (delay / 1000) + "s.");
        ui.removeCallbacks(networkRetry);
        ui.postDelayed(networkRetry, delay);
    }

    /** Any successful exchange proves the network is back. */
    private void clearNetworkError() {
        ui.removeCallbacks(networkRetry);
        netBlocked = false;
        netFailures = 0;
        resumeAfterBlock = false;
    }

    /**
     * Ends a recovery: resumes the audio the block interrupted, and leaves the
     * screen awake only if something is actually playing. A block that started
     * from a manual turn while paused has nothing to resume.
     */
    private void finishRecovery(boolean resume) {
        if (resume) {
            play();
        } else {
            // Playback is the reason to stay lit; a paused screen that was
            // only retrying must let go of the flag.
            setKeepScreenOn(playing());
        }
    }

    /**
     * Re-reads the page while the network is blocked.
     *
     * <p>It only reads; it never turns a page, because a turn whose reply was
     * lost may or may not have happened. Success re-syncs the audio to the
     * page actually on the Kindle's screen, which is also how a page turned
     * during the gap gets picked up.
     */
    private final Runnable networkRetry = new Runnable() {
        @Override
        public void run() {
            if (released || !netBlocked) {
                return;
            }
            if (turning) {
                // A command from before the block is still in flight.
                ui.postDelayed(this, PAGE_CHECK_MS);
                return;
            }
            if (matcher == null) {
                // The audiobook was released while the block was being retried.
                return;
            }
            turning = true;
            final int from = windowFrom();
            final int to = windowTo();
            net.execute(() -> syncPageTextOnWorker(from, to));
        }
    };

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
                    // Keep the session's position current: the framework
                    // extrapolates from the last report, so a stale one would
                    // show a stale scrub position to the paired speaker.
                    updatePlaybackState();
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
            // text is missing; re-reading here would race that retry. While a
            // skipped page is playing, the Kindle still shows that page, so a
            // check would only put the screen back into the same miss state.
            if (!turning && !awaitingText && !skipActive && matcher != null && playing()) {
                turning = true;
                // The page number is a few bytes; the page text is a whole
                // screen and is only fetched when the number moved.
                final int knownPage = lastPage;
                final int from = windowFrom();
                final int to = windowTo();
                net.execute(() -> checkPageOnWorker(knownPage, from, to));
            }
            ui.postDelayed(this, PAGE_CHECK_MS);
        }
    };

    /**
     * The slow text check that keeps the audio and the page together.
     *
     * <p>It samples the window around the unit actually being spoken, not the
     * page range the last match produced: after a backward drift the range is
     * behind the audio, and a window around the stale range would only find the
     * same text again and agree with itself.
     */
    private final Runnable reanchorCheck = new Runnable() {
        @Override
        public void run() {
            if (released || !polling) {
                return;
            }
            if (!turning && !awaitingText && !skipActive && !netBlocked
                    && matcher != null && alignment != null && playing()) {
                requestReanchor();
            }
            ui.postDelayed(this, REANCHOR_MS);
        }
    };

    /**
     * The Kindle's own state, asked slowly and independently of page turns.
     *
     * <p>Nothing here counts as a page failure. An old plugin answers
     * {@code error: unknown command}, which turns the loop off for the session;
     * a timeout is logged and dropped, because a sleeping Kindle, a lost
     * datagram and a blocked radio are indistinguishable and none of them is a
     * reason to break the screen.
     */
    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (released || !heartbeatActive) {
                return;
            }
            // A page turn or a text read owns the worker for a few seconds;
            // asking on top of it would only queue behind and report stale
            // state. The next tick is soon enough.
            if (!heartbeatInFlight && !turning && !netBlocked && matcher != null) {
                heartbeatInFlight = true;
                net.execute(ReadAlongActivity.this::checkHeartbeatOnWorker);
            }
            ui.postDelayed(this, HEARTBEAT_MS);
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
        final int from = windowFrom();
        final int to = windowTo();
        net.execute(() -> {
            try {
                String reply = Protocol.send(host, Protocol.CMD_NEXT, 3000);
                if (!Protocol.REPLY_OK.equals(reply)) {
                    throw Protocol.failure(reply);
                }
            } catch (IOException e) {
                ui.post(() -> turnFailed(e, "next: ", false));
                return;
            }
            fetchPageTextOnWorker(false, from, to);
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
        if (asleep) {
            status("Kindle asleep \u2014 page turns paused");
            return;
        }
        if (turning) {
            return;
        }
        turning = true;
        status(forward ? "Next page..." : "Previous page...");
        final int from = windowFrom();
        final int to = windowTo();
        net.execute(() -> {
            try {
                String reply = Protocol.send(host,
                        forward ? Protocol.CMD_NEXT : Protocol.CMD_PREV, 3000);
                if (!Protocol.REPLY_OK.equals(reply)) {
                    throw Protocol.failure(reply);
                }
            } catch (IOException e) {
                String label = forward ? "next: " : "prev: ";
                ui.post(() -> turnFailed(e, label, false));
                return;
            }
            fetchPageTextOnWorker(true, from, to);
        });
    }

    private void fetchPageText() {
        if (turning) {
            return;
        }
        turning = true;
        final int from = windowFrom();
        final int to = windowTo();
        net.execute(() -> fetchPageTextOnWorker(false, from, to));
    }

    private void fetchPageTextOnWorker(boolean seek, int from, int to) {
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> turnFailed(e, "text: ", true));
            return;
        }
        PageMatcher.Range range = locatePage(page, from, to);
        ui.post(() -> onAdvanced(page, range, seek));
    }

    private void onAdvanced(PageText page, PageMatcher.Range range, boolean seek) {
        turning = false;
        awaitingText = false;
        failures = 0;
        boolean resume = resumeAfterBlock;
        // A reply arrived, so whatever blocked the network is gone.
        clearNetworkError();
        if (range == null) {
            enterMiss(page, false);
            return;
        }
        hideMiss();
        skipActive = false;
        if (seek) {
            // A manual turn is a deliberate change of position: follow it
            // anywhere, exactly as before.
            status(pageStatus(page, range));
            logCorrection("manual-turn", page, range);
            applyRange(page, range, true);
            notePlacement();
        } else {
            // Our own turn should leave the audio alone (it is already
            // mid-sentence at the boundary), but a drifted page can point
            // somewhere else. The policy decides, and refuses a bad guess.
            autoPlace(page, range, "page-turn");
        }
        // A manual turn completed the recovery a retry was waiting for.
        finishRecovery(resume);
    }

    /**
     * Places a page without seeking when the audio is already on it.
     *
     * <p>This is the automatic path: our own page turn and the periodic
     * re-anchor. {@link Reanchor} owns the decision, including the backward
     * cap; a refused decision leaves playback exactly where it was, which is
     * the only safe answer when the alternative is a loop.
     *
     * @return true when the page was applied, false when the audio was left
     *         where it is
     */
    private boolean autoPlace(PageText page, PageMatcher.Range range, String source) {
        int at = position();
        int audioUnit = at < 0 || alignment == null ? -1 : alignment.unitAt(at);
        if (audioUnit < 0) {
            // No position to compare, which happens before the first start.
            // Keeping the old no-seek behaviour is the conservative choice.
            status(pageStatus(page, range));
            applyRange(page, range, false);
            notePlacement();
            return true;
        }
        if (covers(range, audioUnit) || nearPageBoundary(range, at)) {
            // The page genuinely covers the audio again, so a seek-driven
            // conflict, if any, is resolved and corrections are allowed.
            if (seekAudioAuthoritative) {
                Log.i(TAG, "read-along: seek conflict cleared source=" + source
                        + " audioUnit=" + audioUnit + " position=" + at
                        + " unit=" + range.firstUnit + "-" + range.lastUnit
                        + " page=" + page.page + "/" + page.pages);
            }
            seekAudioAuthoritative = false;
            status(pageStatus(page, range));
            applyRange(page, range, false);
            notePlacement();
            return true;
        }
        Reanchor.Decision decision = Reanchor.decide(
                audioUnit, audioUnit, range, sinceBackSeekMs(), lastBackSeekTarget);
        if (!decision.corrected()) {
            Log.d(TAG, "read-along: correction refused source=" + source
                    + " audioUnit=" + audioUnit
                    + " unit=" + range.firstUnit + "-" + range.lastUnit
                    + " page=" + page.page + "/" + page.pages
                    + " confidence=" + confidence(range)
                    + " reason=" + decision.reason);
            return false;
        }
        if (muteCorrection(source, page, range, audioUnit, decision)) {
            // Keep the audio where the seek put it, but adopt the fetched
            // page's range for turn timing. Without this the old, sentence-
            // sized range made maybeAdvance fire again immediately, turning
            // one page per poll. Adopting the range also means an ahead page
            // is not turned again until the audio reaches it, and a behind
            // page is turned again on the next poll: the page follows the
            // audio, one page at a time, without moving it.
            startUnit = range.firstUnit;
            endUnit = Math.max(range.firstUnit, range.lastUnit);
            lastPage = page.page;
            if (page.pages > 0) {
                setPage(page.page, page.pages);
            }
            return false;
        }
        logCorrection(source, page, range);
        status(pageStatus(page, range) + " (auto-corrected)");
        applyRange(page, range, true);
        noteBackSeek(decision);
        notePlacement();
        return true;
    }

    private static boolean covers(PageMatcher.Range range, int unit) {
        return unit >= range.firstUnit && unit <= range.lastUnit;
    }

    /** True when the match's units and the page range share at least one unit. */
    private static boolean overlaps(int first, int last, PageMatcher.Range range) {
        return range != null && range.firstUnit <= last && range.lastUnit >= first;
    }

    /**
     * True when the audio sits within three quarters of a second of the page.
     *
     * <p>Our own page turn fires on the boundary, so the player is often one
     * unit before the new page starts (or a fraction past its end). Treating
     * that as a mismatch would seek to the page start and replay the sentence
     * that straddles the turn, which is the exact behaviour the no-seek path
     * exists to avoid.
     */
    private boolean nearPageBoundary(PageMatcher.Range range, int at) {
        if (at < 0 || alignment == null) {
            return false;
        }
        long start = alignment.units.get(range.firstUnit).startMs();
        long end = alignment.units.get(range.lastUnit).endMs();
        return at + 750 >= start && at <= end + 750;
    }

    // ------------------------------------------------------- auto re-anchor

    /** First unit of the search window, from the page the audio is on. */
    private int windowFrom() {
        if (matcher == null || startUnit < 0) {
            return 0;
        }
        return Reanchor.windowFrom(startUnit);
    }

    /** Last unit of the search window, clamped to the audiobook. */
    private int windowTo() {
        if (matcher == null) {
            return -1;
        }
        if (endUnit < 0) {
            return matcher.unitCount() - 1;
        }
        return Reanchor.windowTo(endUnit, matcher.unitCount());
    }

    /**
     * Asks the Kindle for its visible text and matches it inside the window
     * around the spoken unit. Runs on the UI thread; the request is handed to
     * the network executor.
     */
    private void requestReanchor() {
        if (turning || matcher == null || alignment == null) {
            return;
        }
        int at = position();
        if (at < 0) {
            return;
        }
        final PageMatcher active = matcher;
        final int audioUnit = alignment.unitAt(at);
        final int from = Reanchor.windowFrom(audioUnit);
        final int to = Reanchor.windowTo(audioUnit, active.unitCount());
        if (from < 0 || to < from) {
            return;
        }
        turning = true;
        net.execute(() -> {
            PageText page;
            try {
                page = KindleClient.pageText(host);
            } catch (IOException e) {
                ui.post(() -> onReanchorFailed(e));
                return;
            }
            PageMatcher.Range match = active.locateRange(page.text, from, to);
            ui.post(() -> onReanchored(page, match, from, to));
        });
    }

    /**
     * Applies a windowed match, or deliberately does not.
     *
     * <p>The window was centred on the audio position when the request went
     * out; twelve seconds of narration is a few units, so the decision uses
     * the position at reply time and the window only bounds the search.
     */
    private void onReanchored(PageText page, PageMatcher.Range match, int from, int to) {
        turning = false;
        if (released || !polling) {
            return;
        }
        failures = 0;
        clearNetworkError();
        int at = position();
        int audioUnit = at < 0 || alignment == null ? -1 : alignment.unitAt(at);
        if (audioUnit < 0) {
            return;
        }

        if (startUnit >= 0 && endUnit >= startUnit && overlaps(startUnit, endUnit, match)) {
            // The text is the page the audio is already on. Near the page
            // boundary the player can be a unit past endUnit while the Kindle
            // still shows that page; that is a turn waiting to happen, not
            // drift, and seeking back would replay the page. A seek conflict
            // clears only when the audio itself is inside the match: the
            // stored range may already be a page the audio has not reached.
            if (covers(match, audioUnit)) {
                seekAudioAuthoritative = false;
            }
            lastPage = page.page;
            setPage(page.page, page.pages);
            Log.d(TAG, "read-along: reanchor none audioUnit=" + audioUnit
                    + " page=" + page.page + "/" + page.pages
                    + " confidence=" + confidence(match)
                    + " reason=stored range overlaps the placement"
                    + " window=" + from + "-" + to);
            return;
        }

        Reanchor.Decision decision = Reanchor.decide(
                audioUnit, audioUnit, match, sinceBackSeekMs(), lastBackSeekTarget);
        if (!decision.corrected()) {
            if (match != null && covers(match, audioUnit)) {
                // The text is the page being spoken; the number may simply be
                // stale. Record it so the page check does not re-read it.
                seekAudioAuthoritative = false;
                lastPage = page.page;
                setPage(page.page, page.pages);
            }
            Log.d(TAG, "read-along: reanchor none audioUnit=" + audioUnit
                    + " page=" + page.page + "/" + page.pages
                    + " confidence=" + (match == null ? "0.00" : confidence(match))
                    + " reason=" + decision.reason
                    + " window=" + from + "-" + to);
            return;
        }

        if (muteCorrection("reanchor", page, match, audioUnit, decision)) {
            lastPage = page.page;
            if (page.pages > 0) {
                setPage(page.page, page.pages);
            }
            return;
        }

        logCorrection("reanchor", page, match);
        status(pageStatus(page, match) + " (auto-corrected)");
        applyRange(page, match, true);
        noteBackSeek(decision);
    }

    /**
     * A failed background text read is not a playback failure.
     *
     * <p>A sleeping Kindle stops answering, and nothing the reader did caused
     * it. It does not count toward {@link #MAX_FAILURES} and it does not pause
     * audio: the next page check is the one that reports a real outage.
     */
    private void onReanchorFailed(IOException e) {
        turning = false;
        if (released) {
            return;
        }
        if (haltIfAuthFailure(e)) {
            return;
        }
        Log.d(TAG, "read-along: reanchor skipped (" + e.getMessage() + ")");
    }

    // ------------------------------------------------------------- heartbeat

    /**
     * Reads the Kindle's own state on the network worker.
     *
     * <p>The reply is the same small {@code status} datagram the page check
     * already uses; the heartbeat exists to read it when no page work is
     * happening, so sleep can be noticed before a page turn fails.
     */
    private void checkHeartbeatOnWorker() {
        KindleStatus state;
        try {
            state = KindleClient.status(host);
        } catch (IOException e) {
            ui.post(() -> onHeartbeatFailed(e));
            return;
        }
        ui.post(() -> onHeartbeat(state));
    }

    private void onHeartbeat(KindleStatus state) {
        heartbeatInFlight = false;
        if (released) {
            return;
        }
        updateDevicePill(state);
        Log.i(TAG, "read-along: heartbeat page=" + state.page + "/" + state.pages
                + " battery=" + (state.battery < 0 ? "unknown" : state.battery + "%")
                + " charging=" + state.charging
                + " screen=" + (state.screen.isEmpty() ? "unknown" : state.screen)
                + " version=" + (state.version.isEmpty() ? "unknown" : state.version));
        if (state.isSleeping()) {
            if (!asleep && playing()) {
                enterSleep();
            }
        } else if (state.isAwake() && asleep) {
            wakeFromSleep();
        }
    }

    /**
     * A heartbeat that got no usable reply.
     *
     * <p>The two cases are handled differently on purpose. {@code error:} is a
     * plugin that has no {@code status} command: the loop is pointless, so it
     * stops and nothing is shown. A timeout could be sleep, a lost datagram or
     * a blocked radio; it is not a state, so it is logged and the next tick
     * asks again, leaving today's behaviour untouched.
     */
    private void onHeartbeatFailed(IOException e) {
        heartbeatInFlight = false;
        if (released) {
            return;
        }
        if (Protocol.isAuthFailure(e)) {
            heartbeatUnsupported = true;
            heartbeatActive = false;
            ui.removeCallbacks(heartbeat);
            Log.w(TAG, "read-along: authentication rejected; heartbeat stopped");
            haltWithError(Protocol.AUTH_REJECTED);
            return;
        }
        String detail = e.getMessage() == null ? "no reply" : e.getMessage();
        if (detail.startsWith("error:")) {
            heartbeatUnsupported = true;
            heartbeatActive = false;
            ui.removeCallbacks(heartbeat);
            Log.i(TAG, "read-along: heartbeat off (" + detail + ")");
            return;
        }
        Log.d(TAG, "read-along: heartbeat skipped (" + detail + ")");
    }

    /** Shows the reported battery beside the device address; nothing else. */
    private void updateDevicePill(KindleStatus state) {
        if (devicePill == null) {
            return;
        }
        String text = host == null ? "no device" : host;
        if (state.battery >= 0) {
            text = text + " \u00b7 " + state.battery + "%";
            // A low battery is the one value worth colouring: it is the state
            // that ends a long listen.
            devicePill.setTextColor(state.battery <= 15 ? Ui.ERROR : Ui.MUTED);
        }
        devicePill.setText(text);
    }

    /**
     * The Kindle went to sleep: pause playback and stop the page loops.
     *
     * <p>The heartbeat deliberately keeps running. It is the only way to
     * notice the wake, and it is the one poll that must outlive a paused
     * transport. Play is disabled meanwhile so audio cannot run ahead of a
     * page that cannot turn.
     */
    private void enterSleep() {
        if (asleep || released) {
            return;
        }
        asleep = true;
        polling = false;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(pageCheck);
        ui.removeCallbacks(reanchorCheck);
        if (player != null && playing()) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
                // already stopped
            }
        }
        playButton.setText("Play");
        playButton.setEnabled(false);
        setKeepScreenOn(false);
        updatePlaybackState();
        status("Kindle asleep \u2014 page turns paused");
        Log.i(TAG, "read-along: heartbeat screen=sleeping; playback paused");
    }

    /**
     * The Kindle is awake again: re-anchor the audio to the page it shows
     * before anything starts. Feature 3 makes this safe to do automatically;
     * resuming first would narrate whatever page the audio was left on.
     */
    private void wakeFromSleep() {
        if (!asleep || released) {
            return;
        }
        asleep = false;
        playButton.setEnabled(false);
        status("Kindle awake. Re-syncing...");
        Log.i(TAG, "read-along: heartbeat screen=awake; re-anchoring before resume");
        final int from = windowFrom();
        final int to = windowTo();
        turning = true;
        net.execute(() -> {
            PageText page;
            try {
                page = KindleClient.pageText(host);
            } catch (IOException e) {
                ui.post(() -> onWakeFailed(e));
                return;
            }
            PageMatcher.Range range = locatePage(page, from, to);
            ui.post(() -> onWoken(page, range));
        });
    }

    private void onWoken(PageText page, PageMatcher.Range range) {
        turning = false;
        if (released) {
            return;
        }
        if (range == null) {
            // The normal miss UI already pauses and offers Skip / Re-sync,
            // which is the manual escape from a page the audio cannot place.
            enterMiss(page, false);
            return;
        }
        hideMiss();
        skipActive = false;
        logCorrection("wake", page, range);
        applyRange(page, range, true);
        notePlacement();
        playButton.setEnabled(true);
        status(pageStatus(page, range) + " \u2014 resumed after sleep.");
        Log.i(TAG, "read-along: wake re-anchored page=" + page.page + "/"
                + page.pages + "; playback resumed");
        play();
    }

    /**
     * A wake that could not be re-anchored. Playback stays paused and the
     * reader gets Play back as the explicit override; a failed sync is not
     * worth a failure count or a dead screen.
     */
    private void onWakeFailed(IOException e) {
        turning = false;
        if (released) {
            return;
        }
        if (haltIfAuthFailure(e)) {
            return;
        }
        stopPolling();
        playButton.setEnabled(true);
        playButton.setText("Play");
        errorStatus("Kindle awake, but re-sync failed: " + e.getMessage()
                + ". Playback is paused.");
        Log.w(TAG, "read-along: wake re-anchor failed (" + e.getMessage()
                + "); playback stays paused");
    }

    /** One placement closer to the early re-anchor cadence. */
    private void notePlacement() {
        placements++;
        if (placements >= REANCHOR_EVERY_PAGES) {
            placements = 0;
            ui.removeCallbacks(reanchorCheck);
            ui.post(reanchorCheck);
        }
    }

    private long sinceBackSeekMs() {
        if (lastBackSeekAt == Long.MIN_VALUE) {
            return Long.MAX_VALUE;
        }
        return SystemClock.elapsedRealtime() - lastBackSeekAt;
    }

    private void noteBackSeek(Reanchor.Decision decision) {
        if (decision.action != Reanchor.Action.SEEK_BACK) {
            return;
        }
        lastBackSeekAt = SystemClock.elapsedRealtime();
        lastBackSeekTarget = decision.targetUnit;
    }

    /**
     * The diagnostics trail for a device session.
     *
     * <p>The app has one logging channel, {@link #TAG} on logcat; a session is
     * reviewed with {@code adb logcat -d -s PageTurner/media}. Every automatic
     * move writes the unit, the page and the match confidence here, because
     * those three numbers are what tell a reviewer whether the correction was
     * justified or whether the matcher picked the wrong occurrence.
     */
    private void logCorrection(String source, PageText page, PageMatcher.Range range) {
        Log.i(TAG, "read-along: correction source=" + source
                + " unit=" + range.firstUnit + "-" + range.lastUnit
                + " page=" + page.page + "/" + page.pages
                + " confidence=" + confidence(range)
                + (range.approximate ? " approximate=true" : ""));
    }

    private static String confidence(PageMatcher.Range range) {
        return String.format(Locale.ROOT, "%.2f", range.confidence);
    }

    /**
     * Reads the Kindle's page number without touching its navigation.
     *
     * <p>The page number is the cheap poll; the page text is fetched only when
     * the number actually moved. The window is passed in from the UI thread so
     * this worker never reads mutable page state.
     */
    private void checkPageOnWorker(int knownPage, int from, int to) {
        KindleStatus state;
        try {
            state = KindleClient.status(host);
        } catch (IOException e) {
            ui.post(() -> onPageSyncFailed(e));
            return;
        }
        if (state.page == knownPage) {
            ui.post(this::onPageUnchanged);
            return;
        }
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> onPageSyncFailed(e));
            return;
        }
        PageMatcher.Range range = locatePage(page, from, to);
        ui.post(() -> onPageSynced(page, range));
    }

    /**
     * Reads the visible page text, with no page-number poll in front. Used by
     * the blocked-network retry and by the first sync, where the point is the
     * text itself rather than noticing a turn.
     */
    private void syncPageTextOnWorker(int from, int to) {
        PageText page;
        try {
            page = KindleClient.pageText(host);
        } catch (IOException e) {
            ui.post(() -> onPageSyncFailed(e));
            return;
        }
        PageMatcher.Range range = locatePage(page, from, to);
        ui.post(() -> onPageSynced(page, range));
    }

    /**
     * Window first, whole book second.
     *
     * <p>A repeated phrase near the audio must win over the same words in
     * chapter one. If the page is not in the window, a manual turn may have
     * moved the reader far away, so the global search still gets a chance:
     * it is the old behaviour and the only way to follow a long jump.
     */
    private PageMatcher.Range locatePage(PageText page, int from, int to) {
        if (matcher == null) {
            return null;
        }
        PageMatcher.Range nearby = matcher.locateRange(page.text, from, to);
        if (nearby != null) {
            return nearby;
        }
        return matcher.locateRange(page.text);
    }

    /** The page number did not move; nothing to place. */
    private void onPageUnchanged() {
        turning = false;
        if (released) {
            return;
        }
        failures = 0;
        if (netBlocked) {
            // The status reply proves the transport works again.
            boolean resume = resumeAfterBlock;
            clearNetworkError();
            finishRecovery(resume);
        }
    }

    private void onPageSynced(PageText page, PageMatcher.Range range) {
        turning = false;
        if (released) {
            return;
        }
        boolean recovering = netBlocked;
        if (!recovering && !polling) {
            // Paused or torn down while the read was in flight; the page will
            // be picked up again on the next check after resuming.
            return;
        }
        failures = 0;
        boolean resume = resumeAfterBlock;
        // Any answer at all means the transport works again.
        clearNetworkError();
        if (range == null) {
            enterMiss(page, false);
            return;
        }
        if (recovering) {
            // A page may have turned on the Kindle during the gap. Seeking only
            // when the page actually moved re-syncs that without replaying the
            // page the audio was already inside.
            boolean samePage = page.page == lastPage;
            hideMiss();
            skipActive = false;
            status(pageStatus(page, range)
                    + (samePage ? " (network back)" : " (turned on the Kindle)"));
            if (!samePage) {
                logCorrection("network-recovery", page, range);
            }
            applyRange(page, range, !samePage);
            notePlacement();
            finishRecovery(resume);
            return;
        }
        if (page.page <= 0 || page.page == lastPage) {
            return;
        }
        // Turned on the Kindle: the audio has to jump to wherever the reader
        // went, so this one seeks. Nothing here ever turns a page.
        hideMiss();
        skipActive = false;
        status(pageStatus(page, range) + " (turned on the Kindle)");
        logCorrection("kindle-turn", page, range);
        applyRange(page, range, true);
        notePlacement();
    }

    private void onPageSyncFailed(IOException e) {
        turning = false;
        if (released) {
            return;
        }
        if (haltIfAuthFailure(e)) {
            return;
        }
        if (netBlocked || Protocol.isNetworkBlocked(e)) {
            // Environmental: the screen going off is not a broken page turn, so
            // this keeps backing off instead of counting toward the cap. While
            // already blocked, even a timeout is retried rather than counted:
            // with the radio off, sends fail in more than one way.
            enterNetworkBlock("check: " + e.getMessage());
            return;
        }
        if (!polling) {
            return;
        }
        String detail = e.getMessage();
        failures++;
        status("Page check failed (" + failures + "/" + MAX_FAILURES + "): " + detail);
        if (failures >= MAX_FAILURES) {
            haltWithError("Stopped after " + MAX_FAILURES
                    + " failed page checks: " + detail);
        }
    }

    private void turnFailed(IOException e, String label, boolean textOnly) {
        turning = false;
        if (released) {
            return;
        }
        if (haltIfAuthFailure(e)) {
            return;
        }
        if (netBlocked || Protocol.isNetworkBlocked(e)) {
            // A turn the phone refused: retry the sync, never the turn, because
            // a reply that never arrived may still have moved the page.
            enterNetworkBlock(label + e.getMessage());
            return;
        }
        // The page turn itself succeeded: retrying it would skip pages, so the
        // next poll only asks for the text again.
        awaitingText = textOnly;
        String detail = label + e.getMessage();
        failures++;
        status("Page turn failed (" + failures + "/" + MAX_FAILURES + "): " + detail);
        if (failures >= MAX_FAILURES) {
            haltWithError("Stopped after " + MAX_FAILURES
                    + " failed page turns: " + detail);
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
        clearNetworkError();
        setKeepScreenOn(false);
        playButton.setText("Play");
        playButton.setEnabled(false);
        status("End of audiobook.");
        updatePlaybackState();
    }

    // ---------------------------------------------------------------- speed

    private void cycleSpeed() {
        speed = SPEEDS[(speedIndex(speed) + 1) % SPEEDS.length];
        prefs.edit().putFloat(KEY_SPEED, speed).apply();
        updateMeta();
        // Applied only while playing: on some devices setPlaybackParams on a
        // paused player resumes it, which would make the button start audio.
        // Otherwise the rate is applied by the next start or seek.
        if (playing()) {
            applySpeed();
        } else {
            // applySpeed() republishes the state; while paused, the new rate
            // still has to reach the session because it is part of the state.
            updatePlaybackState();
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
            updateMeta();
            updatePlaybackState();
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
        updateMeta();
        updatePlaybackState();
    }

    private void setPage(int page, int pages) {
        pageCount = pages;
        pageText = "p. " + page + "/" + pages;
        updateMeta();
    }

    /**
     * One quiet line for the numbers: page, rate and current words per minute.
     *
     * <p>The rate is the only interactive part, so it is underlined; tapping
     * the line cycles it, which replaces the separate speed button without
     * hiding the setting.
     */
    private void updateMeta() {
        if (metaLabel == null) {
            return;
        }
        String rate = labelFor(speed);
        // wordsPerMinute is the file's own pace at 1.0x; what the reader wants to
        // know is how fast it is going *now*, so scale it by the current rate.
        int base = alignment == null ? 0 : alignment.wordsPerMinute;
        int wpm = base > 0 ? Math.round(base * speed) : 0;

        // Only page and pace belong here. The rate is already a visible chip, so
        // echoing it on an otherwise empty line just looks like a stray label.
        StringBuilder line = new StringBuilder();
        if (!pageText.isEmpty()) {
            line.append(pageText);
        }
        if (wpm > 0) {
            if (line.length() > 0) {
                line.append("  \u00b7  ");
            }
            line.append("~").append(wpm).append(" wpm");
        }
        metaLabel.setText(line);
        // An empty line still occupies height and reads as a missing
        // value, so it is removed until there is something to say.
        metaLabel.setVisibility(line.length() == 0 ? View.GONE : View.VISIBLE);
        if (rateButton != null) {
            rateButton.setText(rate);
        }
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

    /** Whole decimal megabytes; 0 reads as "unknown" rather than "0 MB". */
    private static String mbLabel(long bytes) {
        if (bytes <= 0) {
            return "unknown size";
        }
        return Math.max(1, Math.round(bytes / 1_000_000.0)) + " MB";
    }
}
