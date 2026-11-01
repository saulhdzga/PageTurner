package dev.pageturner.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.Protocol;

/**
 * Remote control: scan the LAN for a Kindle running pageturn.koplugin, then
 * turn pages.
 *
 * <p>Two input modes: two large buttons, or a swipe pad where dragging left or
 * right turns a page. The layout adapts to orientation — buttons sit side by
 * side in landscape, stacked in portrait.
 *
 * <p>An active {@link MediaSession} is held so media commands from a paired
 * wearable (e.g. a band's music controls) are routed here instead of to a music
 * app.
 */
public class MainActivity extends Activity {

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    private static final String KEY_TOUCH_MODE = "touch_mode";

    private static final int BG = 0xFF111111;
    private static final int CARD = 0xFF1C1C20;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;
    private static final int ACCENT = 0xFF2D4A6B;

    private static final int SWIPE_THRESHOLD_DP = 56;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private String target;
    private MediaSession mediaSession;
    private boolean touchMode;

    private TextView deviceLabel;
    private TextView mediaLabel;
    private TextView statusLabel;
    private LinearLayout deviceList;
    private LinearLayout mainArea;
    private Button modeButton;
    private Button readAlongButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        target = prefs.getString(KEY_IP, null);
        touchMode = prefs.getBoolean(KEY_TOUCH_MODE, false);
        setContentView(buildUi());
        renderMainArea();
        refreshDeviceUi();
        setupMediaSession();
        if (target == null) {
            scan();
        }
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
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        renderMainArea();
    }

    // ------------------------------------------------------- media session

    /**
     * Claim the media session so wearable transport controls arrive here.
     *
     * <p>Reports PLAYING without playing anything: that is what puts this
     * session at the top of Android's media-button routing.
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

            @Override
            public void onPlay() {
                onMediaCommand("play", Protocol.CMD_NEXT);
            }

            @Override
            public void onPause() {
                onMediaCommand("pause", Protocol.CMD_PREV);
            }
        });

        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);

        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackState.STATE_PLAYING, 0, 1.0f)
                .build());

        mediaSession.setActive(true);
        mediaLabel.setText("Media session: active");
    }

    private void onMediaCommand(String name, String pageCommand) {
        ui.post(() -> mediaLabel.setText("Media: " + name));
        turn(pageCommand);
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
        title.setText("PageTurner");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        deviceLabel = new TextView(this);
        deviceLabel.setTextColor(MUTED);
        deviceLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        header.addView(deviceLabel);

        root.addView(header);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(pad, 0, pad, dp(6));

        Button scanButton = new Button(this);
        scanButton.setText("Scan");
        scanButton.setAllCaps(false);
        scanButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        scanButton.setOnClickListener(v -> scan());
        controls.addView(scanButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        modeButton = new Button(this);
        modeButton.setAllCaps(false);
        modeButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        modeButton.setOnClickListener(v -> toggleMode());
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        modeParams.leftMargin = dp(8);
        controls.addView(modeButton, modeParams);

        Button libraryButton = new Button(this);
        libraryButton.setText("Library");
        libraryButton.setAllCaps(false);
        libraryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        libraryButton.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, LibraryActivity.class)));
        LinearLayout.LayoutParams libParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        libParams.leftMargin = dp(8);
        controls.addView(libraryButton, libParams);

        root.addView(controls);

        LinearLayout readAlongRow = new LinearLayout(this);
        readAlongRow.setPadding(pad, 0, pad, dp(6));

        readAlongButton = new Button(this);
        readAlongButton.setText("Read along");
        readAlongButton.setAllCaps(false);
        readAlongButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        readAlongButton.setOnClickListener(v -> openReadAlong());
        readAlongRow.addView(readAlongButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(readAlongRow);

        mediaLabel = new TextView(this);
        mediaLabel.setTextColor(MUTED);
        mediaLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mediaLabel.setPadding(pad, 0, pad, dp(6));
        root.addView(mediaLabel);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        listParams.setMargins(pad, 0, pad, 0);
        root.addView(deviceList, listParams);

        mainArea = new LinearLayout(this);
        mainArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mainParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mainParams.setMargins(pad, dp(6), pad, dp(4));
        root.addView(mainArea, mainParams);

        statusLabel = new TextView(this);
        statusLabel.setTextColor(MUTED);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setPadding(pad, 0, pad, dp(14));
        root.addView(statusLabel);

        return root;
    }

    /** Rebuilds the button/pad area; called on start and on rotation. */
    private void renderMainArea() {
        if (mainArea == null) {
            return;
        }
        mainArea.removeAllViews();
        modeButton.setText(touchMode ? "Mode: Touch" : "Mode: Buttons");

        // Without explicit MATCH_PARENT params the child measures to WRAP_CONTENT,
        // so the weighted buttons collapse instead of filling the area.
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

        if (touchMode) {
            mainArea.addView(buildSwipePad(), fill);
        } else {
            mainArea.addView(buildButtons(), fill);
        }
        refreshDeviceUi();
    }

    private View buildButtons() {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);

        Button prev = bigButton("↑  Prev", CARD);
        Button next = bigButton("Next  ↓", ACCENT);
        prev.setOnClickListener(v -> turn(Protocol.CMD_PREV));
        next.setOnClickListener(v -> turn(Protocol.CMD_NEXT));

        prev.setTag("prev");
        next.setTag("next");

        if (landscape) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            np.leftMargin = dp(12);
            row.addView(prev, lp);
            row.addView(next, np);
        } else {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            np.topMargin = dp(12);
            row.addView(prev, lp);
            row.addView(next, np);
        }
        return row;
    }

    /**
     * A single large surface: drag left for next, drag right for prev.
     * A short tap on the right/left half also turns, so the pad is usable
     * either way.
     */
    private View buildSwipePad() {
        FrameLayout pad = new FrameLayout(this);
        pad.setBackgroundColor(CARD);

        TextView hint = new TextView(this);
        hint.setText("swipe  ←  next     ·     prev  →");
        hint.setTextColor(MUTED);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        hint.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        pad.addView(hint, hp);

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
                        turn(dx < 0 ? Protocol.CMD_NEXT : Protocol.CMD_PREV);
                    } else if (Math.abs(dx) < dp(16) && Math.abs(dy) < dp(16)) {
                        // tap: right half = next, left half = prev
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        turn(event.getX() > v.getWidth() / 2f
                                ? Protocol.CMD_NEXT : Protocol.CMD_PREV);
                    }
                    return true;
                default:
                    return true;
            }
        });

        return pad;
    }

    private Button bigButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        b.setTextColor(TEXT);
        b.setBackgroundColor(color);
        return b;
    }

    private void toggleMode() {
        touchMode = !touchMode;
        prefs.edit().putBoolean(KEY_TOUCH_MODE, touchMode).apply();
        renderMainArea();
    }

    private void refreshDeviceUi() {
        deviceLabel.setText(target == null ? "no device" : target);
        boolean ready = target != null;
        readAlongButton.setEnabled(ready);
        setEnabledRecursive(mainArea, ready);
        if (mainArea != null) {
            mainArea.setAlpha(ready ? 1f : 0.35f);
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

    private void status(String text) {
        statusLabel.setText(text == null ? "" : text);
    }

    // ------------------------------------------------------------ actions

    private void scan() {
        status("scanning...");
        net.execute(() -> {
            String local = localIpv4();
            String prefix = Protocol.subnetPrefixFrom(local);
            if (prefix == null) {
                ui.post(() -> status("no Wi-Fi IPv4 address"));
                return;
            }
            List<String> found = Protocol.scan(prefix, 1200);
            ui.post(() -> {
                deviceList.removeAllViews();
                if (found.isEmpty()) {
                    status("no Kindle answered on " + prefix + "0/24");
                } else {
                    status(found.size() + " found");
                    for (String ip : found) {
                        deviceList.addView(deviceRow(ip));
                    }
                    if (target == null || !found.contains(target)) {
                        select(found.get(0));
                    }
                }
                refreshDeviceUi();
            });
        });
    }

    private View deviceRow(String ip) {
        TextView row = new TextView(this);
        row.setText(ip);
        row.setTextColor(TEXT);
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setBackgroundColor(CARD);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(8);
        row.setLayoutParams(p);
        row.setOnClickListener(v -> {
            select(ip);
            status("selected " + ip);
        });
        return row;
    }

    private void select(String ip) {
        target = ip;
        prefs.edit().putString(KEY_IP, ip).apply();
        refreshDeviceUi();
    }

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
            try {
                String reply = Protocol.send(ip, command, 1500);
                message = command + " -> " + reply;
            } catch (Exception e) {
                message = command + " failed: " + e.getClass().getSimpleName();
            }
            final String finalMessage = message;
            ui.post(() -> status(finalMessage));
        });
    }

    // ------------------------------------------------------------- utils

    /** First non-loopback IPv4 address, or null. */
    private static String localIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                for (java.net.InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr.getAddress().length == 4) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return null;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
