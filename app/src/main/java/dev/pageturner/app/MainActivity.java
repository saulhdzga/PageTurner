package dev.pageturner.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
    /** Current value of the two-line mode cell in the action row. */
    private TextView modeValue;
    private Button readAlongButton;
    /** The swipe surface currently shown, or null in button mode. */
    private View padView;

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
        mediaLabel.setText("media session active");
    }

    private void onMediaCommand(String name, String pageCommand) {
        ui.post(() -> mediaLabel.setText("media: " + name));
        turn(pageCommand);
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        int pad = Ui.dp(this, Ui.PAD);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // Header: identity on the left, the device it is paired with on the
        // right, so the address answers "what am I controlling?" at a glance.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, Ui.dp(this, 20), pad, 0);

        header.addView(Ui.display(this, "PageTurner"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        deviceLabel = Ui.pill(this, "no device");
        header.addView(deviceLabel);

        root.addView(header);

        // The media session is plumbing, not an action. One micro line under the
        // address, with a dot that carries the state instead of a full sentence.
        mediaLabel = Ui.micro(this, "");
        LinearLayout mediaRow = new LinearLayout(this);
        mediaRow.setOrientation(LinearLayout.HORIZONTAL);
        mediaRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        mediaRow.setPadding(pad, Ui.dp(this, 8), pad, 0);

        View mediaDot = Ui.dot(this, Ui.OK);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 8), Ui.dp(this, 8));
        dotParams.rightMargin = Ui.dp(this, 6);
        mediaRow.addView(mediaDot, dotParams);
        mediaRow.addView(mediaLabel);

        root.addView(mediaRow);

        // Three equally sized secondary actions. They share one row and one
        // height so none of them reads as more important than the others.
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(pad, Ui.dp(this, 16), pad, 0);

        Button scanButton = Ui.secondaryButton(this, "Scan");
        scanButton.setOnClickListener(v -> scan());
        actions.addView(scanButton, actionParams(0));

        actions.addView(buildModeCell(), actionParams(Ui.GAP));

        Button libraryButton = Ui.secondaryButton(this, "Library");
        libraryButton.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, LibraryActivity.class)));
        actions.addView(libraryButton, actionParams(Ui.GAP));

        root.addView(actions);

        // The one primary action of this screen: go and listen.
        LinearLayout readAlongRow = new LinearLayout(this);
        readAlongRow.setPadding(pad, Ui.dp(this, Ui.GAP), pad, 0);

        readAlongButton = Ui.primaryButton(this, "Read along");
        readAlongButton.setOnClickListener(v -> openReadAlong());
        readAlongRow.addView(readAlongButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52)));

        root.addView(readAlongRow);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        listParams.setMargins(pad, Ui.dp(this, Ui.GAP), pad, 0);
        root.addView(deviceList, listParams);

        mainArea = new LinearLayout(this);
        mainArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mainParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mainParams.setMargins(pad, Ui.dp(this, Ui.SECTION), pad, Ui.dp(this, Ui.GAP));
        root.addView(mainArea, mainParams);

        statusLabel = Ui.label(this, "");
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setPadding(pad, 0, pad, Ui.dp(this, 16));
        root.addView(statusLabel);

        return root;
    }

    private LinearLayout.LayoutParams actionParams(int startGapDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 52), 1f);
        params.leftMargin = Ui.dp(this, startGapDp);
        return params;
    }

    /**
     * The mode toggle as a two-line secondary cell.
     *
     * <p>Three buttons of equal width on a 360 dp screen leave about 77 dp for
     * text; "Mode: Buttons" at 15 sp needs more than that and would truncate.
     * A micro caption plus the value keeps the row equal-height and reads
     * faster than a label/value string.
     */
    private View buildModeCell() {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setBackground(Ui.secondarySurface(this));
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setOnClickListener(v -> toggleMode());

        TextView caption = Ui.micro(this, "mode");
        caption.setGravity(Gravity.CENTER);
        cell.addView(caption);

        modeValue = Ui.title(this, "");
        modeValue.setGravity(Gravity.CENTER);
        cell.addView(modeValue);

        return cell;
    }

    /** Rebuilds the button/pad area; called on start and on rotation. */
    private void renderMainArea() {
        if (mainArea == null) {
            return;
        }
        mainArea.removeAllViews();
        padView = null;
        modeValue.setText(touchMode ? "Touch" : "Buttons");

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

        // The two keys are a pair, so they share the secondary surface. The
        // accent belongs to "Read along", the one primary action above them.
        Button prev = Ui.secondaryButton(this, "\u2191  Prev");
        Button next = Ui.secondaryButton(this, "Next  \u2193");
        prev.setOnClickListener(v -> turn(Protocol.CMD_PREV));
        next.setOnClickListener(v -> turn(Protocol.CMD_NEXT));

        prev.setTag("prev");
        next.setTag("next");

        if (landscape) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            np.leftMargin = Ui.dp(this, Ui.GAP);
            row.addView(prev, lp);
            row.addView(next, np);
        } else {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            np.topMargin = Ui.dp(this, Ui.GAP);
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
        FrameLayout pad = Ui.pad(this);
        padView = pad;

        // Two columns, each an arrow over its page direction. The arrows are
        // much larger than the labels because the gesture is the message; the
        // caption below names the other way to use the same surface.
        pad.addView(Ui.padContent(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        final float[] downX = new float[1];
        final float[] downY = new float[1];
        final int threshold = Ui.dp(this, SWIPE_THRESHOLD_DP);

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
                    } else if (Math.abs(dx) < Ui.dp(this, 16) && Math.abs(dy) < Ui.dp(this, 16)) {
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

    private void toggleMode() {
        touchMode = !touchMode;
        prefs.edit().putBoolean(KEY_TOUCH_MODE, touchMode).apply();
        renderMainArea();
    }

    private void refreshDeviceUi() {
        boolean ready = target != null;
        // A MUTED dot only when there is an address; "no device" needs no
        // decoration, and the pill is already the quietest element in the row.
        deviceLabel.setText(ready ? "\u25CF  " + target : "no device");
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
        TextView row = Ui.body(this, ip);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(Ui.dp(this, 52));
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        // Rows are buttons too: the pressed fill is what makes a naked surface
        // feel selectable without adding an icon or a chevron.
        row.setBackground(Ui.tappableCard(this, 14));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = Ui.dp(this, 8);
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
}
