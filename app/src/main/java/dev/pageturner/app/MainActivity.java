package dev.pageturner.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.Protocol;

/**
 * Remote control for a Kindle running pageturn.koplugin.
 *
 * <p>The screen answers one question before anything else: is the Kindle there?
 * The badge under the title says so, and the pad is the only thing left to
 * touch. Discovery, the axis choice and the CWA credentials all moved to
 * {@link SettingsActivity}, which is where a reader goes when something is
 * wrong, not while turning pages.
 *
 * <p>An active {@link MediaSession} is held so media commands from a paired
 * wearable (e.g. a band's music controls) are routed here instead of to a music
 * app. It answers skip commands only: this screen owns no audio, and the
 * read-along screen owns its own session while it is on screen.
 */
public class MainActivity extends Activity {

    private static final String TAG = "PageTurner/media";

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    /** Shared with the read-along screen: one axis choice for both pads. */
    private static final String KEY_PAD_VERTICAL = "pad_vertical";

    /** Long enough for a busy device to answer, short enough to stay invisible. */
    private static final int PING_TIMEOUT_MS = 900;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    /** Pings run apart from page turns so a probe never delays a turn. */
    private final ExecutorService probe = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private String target;
    private MediaSession mediaSession;

    /** Last contact with the Kindle succeeded. Not the same as "has an address". */
    private boolean connected;
    private boolean pingInFlight;

    private TextView deviceLabel;
    private TextView mediaLabel;
    private TextView statusLabel;
    private LinearLayout mainArea;
    private boolean padVertical;
    private Button readAlongButton;
    /** The swipe surface currently shown, or null while the area is disabled. */
    private View padView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        target = prefs.getString(KEY_IP, null);
        setContentView(buildUi());
        padVertical = prefs.getBoolean(KEY_PAD_VERTICAL, false);
        renderMainArea();
        refreshDeviceUi();
        setupMediaSession();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Settings can change the address or the axis while this screen is
        // paused, so both are re-read rather than cached in a field.
        String stored = prefs.getString(KEY_IP, null);
        boolean addressChanged = stored == null ? target != null : !stored.equals(target);
        target = stored;
        boolean axisNow = prefs.getBoolean(KEY_PAD_VERTICAL, false);
        if (axisNow != padVertical) {
            padVertical = axisNow;
            renderMainArea();
        }
        if (addressChanged) {
            // An address is a claim, not a fact: the badge stays disconnected
            // until this address answers.
            connected = false;
        }
        refreshDeviceUi();
        refreshConnection();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        net.shutdownNow();
        probe.shutdownNow();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        renderMainArea();
    }

    // ------------------------------------------------------- media session

    /**
     * Claim the media session so a paired band's two buttons turn pages.
     *
     * <p>Only skip commands are handled, and only skip actions are advertised.
     * Transport (play/pause) is deliberately absent: this screen plays nothing,
     * so a pause pressed on a Bluetooth speaker must not be answered here. It
     * used to be mapped to {@code prev}, which turned the Kindle's page back
     * and made read-along re-seek to the start of that page.
     *
     * <p>The state is PAUSED, not PLAYING. PLAYING was a claim about audio that
     * does not exist, and Android's media-button routing is driven by the app
     * that actually plays: read-along publishes a real PLAYING state and wins
     * while its audio runs, while this session stays in the stack and keeps
     * receiving skip keys when nothing is playing. A playing session would only
     * make this screen compete with read-along for a button it cannot honour.
     */
    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "PageTurner");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onSkipToNext() {
                onMediaCommand("skip_next", Protocol.CMD_NEXT);
            }

            @Override
            public void onSkipToPrevious() {
                onMediaCommand("skip_prev", Protocol.CMD_PREV);
            }
        });

        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);

        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackState.STATE_PAUSED, 0, 1.0f)
                .build());

        mediaSession.setActive(true);
        mediaLabel.setText("media session active");
    }

    private void onMediaCommand(String name, String pageCommand) {
        Log.i(TAG, "media: " + name);
        ui.post(() -> mediaLabel.setText("media: " + name));
        turn(pageCommand);
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        int pad = Ui.dp(this, Ui.PAD);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // Header: identity on the left, the one entry to configuration on the
        // right. Nothing here turns a page, so nothing here competes with the pad.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, Ui.dp(this, 20), pad, 0);

        header.addView(Ui.display(this, "PageTurner"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView settingsButton = Ui.textButton(this, "Settings");
        settingsButton.setBackground(headerEntryBackground());
        settingsButton.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, SettingsActivity.class)));
        header.addView(settingsButton);

        root.addView(header);

        // The badge replaced the address pill: an address says where the app
        // would send a packet, the badge says whether anything is listening.
        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setGravity(Gravity.CENTER_VERTICAL);
        badgeRow.setPadding(pad, Ui.dp(this, 8), pad, 0);

        deviceLabel = Ui.pill(this, "");
        badgeRow.addView(deviceLabel);

        // The media session is plumbing, not an action. It keeps its own line,
        // without a second dot next to the connection one.
        mediaLabel = Ui.micro(this, "");
        LinearLayout.LayoutParams mediaParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mediaParams.leftMargin = Ui.dp(this, Ui.GAP);
        mediaLabel.setGravity(Gravity.END);
        badgeRow.addView(mediaLabel, mediaParams);

        root.addView(badgeRow);

        // Library is the only secondary action left: Scan and the axis cell
        // moved to Settings, so it gets the full row instead of a third of it.
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(pad, Ui.dp(this, 16), pad, 0);

        Button libraryButton = Ui.secondaryButton(this, "Library");
        libraryButton.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, LibraryActivity.class)));
        actions.addView(libraryButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52)));

        root.addView(actions);

        // The one primary action of this screen: go and listen.
        LinearLayout readAlongRow = new LinearLayout(this);
        readAlongRow.setPadding(pad, Ui.dp(this, Ui.GAP), pad, 0);

        readAlongButton = Ui.primaryButton(this, "Read along");
        readAlongButton.setOnClickListener(v -> openReadAlong());
        readAlongRow.addView(readAlongButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52)));

        root.addView(readAlongRow);

        mainArea = new LinearLayout(this);
        mainArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mainParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mainParams.setMargins(pad, Ui.dp(this, Ui.SECTION), pad, Ui.dp(this, Ui.GAP));
        // A landscape phone leaves the weighted row almost nothing, and the pad's
        // labels were clipped away entirely. A floor plus a scroll container means
        // content is never cut: it either fits or it can be scrolled to.
        mainArea.setMinimumHeight(Ui.dp(this, 220));
        root.addView(mainArea, mainParams);

        statusLabel = Ui.label(this, "");
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setPadding(pad, 0, pad, Ui.dp(this, 16));
        root.addView(statusLabel);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /**
     * Rebuilds the turn surface; called on start and on rotation, and whenever
     * the axis changed in Settings.
     */
    private void renderMainArea() {
        if (mainArea == null) {
            return;
        }
        mainArea.removeAllViews();
        padView = null;

        // Without explicit MATCH_PARENT params the child measures to WRAP_CONTENT,
        // so the pad collapses instead of filling the area.
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        padView = Ui.actionPad(this, padVertical,
                () -> turn(Protocol.CMD_PREV),
                () -> turn(Protocol.CMD_NEXT));
        mainArea.addView(padView, fill);
        refreshDeviceUi();
    }

    /**
     * The badge is the only place connection state is shown, so it has to
     * distinguish three things that read very differently to a waiting reader:
     * nothing configured, configured but silent, and answering.
     */
    private void refreshDeviceUi() {
        boolean ready = target != null;
        boolean live = ready && connected;
        String text;
        if (!ready) {
            text = "no Kindle set";
        } else {
            text = live ? "Kindle connected" : "Kindle disconnected";
        }
        // The dot is part of the label, not a separate glyph: at 11 sp a bullet
        // in the same colour is enough, and a screen reader does not say "dot".
        deviceLabel.setText("\u25CF  " + text);
        deviceLabel.setTextColor(live ? Ui.OK : Ui.MUTED);

        readAlongButton.setEnabled(ready);
        setEnabledRecursive(mainArea, ready);
        // The buttons carry their own disabled fill. The pad has no state
        // drawable, so dimming is the only honest way to show it cannot turn
        // pages yet.
        if (padView != null) {
            padView.setAlpha(ready ? 1f : 0.6f);
        }
    }

    private static void setEnabledRecursive(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                setEnabledRecursive(group.getChildAt(i), enabled);
            }
        }
    }

    /**
     * Touch feedback for the header entry, without a ripple.
     *
     * <p>A ripple whose animation is cut short by this screen pausing can stay
     * painted at full alpha, turning the quiet label into a grey block. The
     * entry only needs to acknowledge a touch, and a flat pressed tint carries
     * no animation state to leave behind.
     */
    private Drawable headerEntryBackground() {
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(Ui.RAISED);
        pressed.setCornerRadius(Ui.dp(this, 14));

        GradientDrawable rest = new GradientDrawable();
        rest.setColor(0x00000000);
        rest.setCornerRadius(Ui.dp(this, 14));

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, rest);
        return states;
    }

    private void status(String text) {
        status(text, false);
    }

    /**
     * A failed command is the one message the reader must not miss, so it gets
     * the error colour instead of blending into the muted status line.
     */
    private void status(String text, boolean error) {
        if (statusLabel == null) {
            return;
        }
        statusLabel.setTextColor(error ? Ui.ERROR : Ui.MUTED);
        statusLabel.setText(text == null ? "" : text);
    }

    // ------------------------------------------------------------ actions

    private void openReadAlong() {
        if (target == null) {
            return;
        }
        startActivity(new android.content.Intent(this, ReadAlongActivity.class)
                .putExtra(ReadAlongActivity.EXTRA_HOST, target));
    }

    private void turn(String command) {
        final String ip = target;
        if (ip == null) {
            return;
        }
        status(command + "...");
        net.execute(() -> {
            String message;
            boolean failed;
            try {
                String reply = Protocol.send(ip, command, 1500);
                message = command + " -> " + reply;
                failed = false;
            } catch (Exception e) {
                message = command + " failed: " + e.getClass().getSimpleName();
                failed = true;
            }
            final String finalMessage = message;
            final boolean finalFailed = failed;
            ui.post(() -> {
                status(finalMessage, finalFailed);
                setConnected(!finalFailed);
                // Every turn is a contact point, and a failed one is the
                // signal: no polling loop, no timer, just events that already
                // happened.
                refreshConnection();
            });
        });
    }

    // ---------------------------------------------------------- connection

    /**
     * Sends one ping and records the result.
     *
     * <p>Guarded so a burst of events (resume plus a turn) cannot queue a
     * stack of probes, and run on its own executor so a dead Kindle's timeout
     * never delays the next page turn.
     */
    private void refreshConnection() {
        final String ip = target;
        if (ip == null) {
            setConnected(false);
            return;
        }
        if (pingInFlight) {
            return;
        }
        pingInFlight = true;
        probe.execute(() -> {
            boolean alive = Protocol.isAlive(ip, PING_TIMEOUT_MS);
            ui.post(() -> {
                pingInFlight = false;
                // The address may have changed while the probe was in flight.
                if (ip.equals(target)) {
                    setConnected(alive);
                }
            });
        });
    }

    private void setConnected(boolean alive) {
        if (connected == alive) {
            return;
        }
        connected = alive;
        refreshDeviceUi();
    }
}
