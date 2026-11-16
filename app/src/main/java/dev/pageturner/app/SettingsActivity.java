package dev.pageturner.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.core.content.FileProvider;

import dev.pageturner.core.Protocol;
import dev.pageturner.core.UdpAuth;

/**
 * Everything that configures the remote instead of using it.
 *
 * <p>These settings used to live where the reader needed them least: the sweep
 * sat next to the page pad, and the CWA credentials were an alert dialog behind
 * the library's overflow menu. Here they are grouped by what they configure, and
 * every field writes its preference as it changes — configuration is not a form
 * to submit, it is a value that is simply current.
 */
public class SettingsActivity extends Activity {

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    /** Shared with the remote and read-along screens: one axis choice for all pads. */
    private static final String KEY_PAD_VERTICAL = "pad_vertical";
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CWA_USER = "cwa_user";
    private static final String KEY_CWA_PASS = "cwa_pass";
    private static final String KEY_CF_ID = "cf_access_id";
    private static final String KEY_CF_SECRET = "cf_access_secret";
    /** Which catalogue and progress source the library reads. */
    private static final String KEY_BACKEND = "backend";
    private static final String KEY_BOOKORBIT_URL = "bookorbit_url";
    private static final String KEY_BOOKORBIT_USER = "bookorbit_user";
    private static final String KEY_BOOKORBIT_PASS = "bookorbit_pass";
    private static final String KEY_BOOKORBIT_API_KEY = "bookorbit_api_key";
    private static final String BACKEND_CWA = "cwa";
    private static final String BACKEND_BOOKORBIT = "bookorbit";

    /** Long enough for a Wi-Fi round trip, short enough not to feel hung. */
    private static final int SCAN_WINDOW_MS = 1200;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private boolean padVertical;
    private String backend = BACKEND_CWA;

    private TextView addressValue;
    private TextView scanStatus;
    private LinearLayout foundList;
    private EditText addressField;
    private TextView pairStatus;
    private Button pairButton;
    private Button forgetButton;
    private TextView horizontalCell;
    private TextView verticalCell;
    private TextView backendCwaCell;
    private TextView backendBookOrbitCell;

    private LinearLayout shotsList;
    private TextView shotsStatus;
    private boolean shotsLoading;

    /** True while the code itself rewrites the address field. */
    private boolean suppressAddressWatch;
    private boolean scanning;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        padVertical = prefs.getBoolean(KEY_PAD_VERTICAL, false);
        backend = BACKEND_BOOKORBIT.equals(prefs.getString(KEY_BACKEND, BACKEND_CWA))
                ? BACKEND_BOOKORBIT : BACKEND_CWA;
        setContentView(buildUi());
        refreshAddress();
        refreshPairing();
        refreshAxis();
        refreshBackend();
        loadShots();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.shutdownNow();
    }

    // ------------------------------------------------------------------ ui

    private View buildUi() {
        int pad = Ui.dp(this, Ui.PAD);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Ui.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, Ui.dp(this, 20), pad, 0);
        header.addView(Ui.display(this, "Settings"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView done = Ui.textButton(this, "Done");
        done.setOnClickListener(v -> finish());
        header.addView(done);
        root.addView(header);

        root.addView(sectionLabel("Kindle", pad));
        root.addView(kindleCard(pad));

        root.addView(sectionLabel("Turn pad", pad));
        root.addView(padCard(pad));

        root.addView(sectionLabel("Calibre (CWA)", pad));
        root.addView(cwaCard(pad));

        root.addView(sectionLabel("BookOrbit", pad));
        root.addView(bookOrbitCard(pad));

        root.addView(sectionLabel("Screenshots", pad));
        root.addView(shotsCard(pad));

        // Trailing space so the last field is not flush against the screen edge
        // once the keyboard pushes the content up.
        View tail = new View(this);
        tail.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, Ui.SECTION)));
        root.addView(tail);

        return scroll;
    }

    private TextView sectionLabel(String text, int pad) {
        TextView label = Ui.micro(this, text.toUpperCase(java.util.Locale.ROOT));
        label.setPadding(pad, Ui.dp(this, Ui.SECTION), pad, Ui.dp(this, 8));
        return label;
    }

    private LinearLayout card(int pad) {
        LinearLayout card = Ui.card(this, 18);
        int inner = Ui.dp(this, 16);
        card.setPadding(inner, inner, inner, inner);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(pad, 0, pad, 0);
        card.setLayoutParams(params);
        return card;
    }

    // --------------------------------------------------------------- kindle

    private View kindleCard(int pad) {
        LinearLayout card = card(pad);

        card.addView(Ui.micro(this, "CURRENT ADDRESS"));
        addressValue = Ui.body(this, "");
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        valueParams.topMargin = Ui.dp(this, 4);
        card.addView(addressValue, valueParams);

        Button scan = Ui.secondaryButton(this, "Scan");
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        scanParams.topMargin = Ui.dp(this, 12);
        scan.setOnClickListener(v -> scan());
        card.addView(scan, scanParams);

        scanStatus = Ui.micro(this, "");
        scanStatus.setVisibility(View.GONE);
        scanStatus.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(scanStatus);

        foundList = new LinearLayout(this);
        foundList.setOrientation(LinearLayout.VERTICAL);
        card.addView(foundList);

        pairStatus = Ui.micro(this, "");
        pairStatus.setPadding(0, Ui.dp(this, 16), 0, 0);
        card.addView(pairStatus);

        pairButton = Ui.secondaryButton(this, "Pair this phone");
        LinearLayout.LayoutParams pairParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        pairParams.topMargin = Ui.dp(this, 8);
        pairButton.setOnClickListener(v -> pair());
        card.addView(pairButton, pairParams);

        forgetButton = Ui.secondaryButton(this, "Forget key on this phone");
        LinearLayout.LayoutParams forgetParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        forgetParams.topMargin = Ui.dp(this, 8);
        forgetButton.setOnClickListener(v -> forgetPairing());
        card.addView(forgetButton, forgetParams);

        TextView manual = Ui.micro(this, "MANUAL ADDRESS");
        manual.setPadding(0, Ui.dp(this, 16), 0, 0);
        card.addView(manual);

        addressField = field("192.168.1.42", prefs.getString(KEY_IP, ""));
        addressField.addTextChangedListener(new Watcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (suppressAddressWatch) {
                    return;
                }
                String typed = s.toString().trim();
                // Partial input is normal while typing; only refuse what could
                // never be a host, so the preference is not poisoned mid-edit.
                if (!typed.isEmpty() && !isAddressLike(typed)) {
                    return;
                }
                setTarget(typed.isEmpty() ? null : typed, false);
            }
        });
        card.addView(addressField);

        TextView hint = Ui.micro(this,
                "Type an address when the network blocks the broadcast sweep. Saved as you type.");
        hint.setPadding(0, Ui.dp(this, 6), 0, 0);
        card.addView(hint);

        return card;
    }

    private void refreshAddress() {
        if (addressValue == null) {
            return;
        }
        String ip = prefs.getString(KEY_IP, null);
        addressValue.setText(ip == null ? "not set" : ip);
        addressValue.setTextColor(ip == null ? Ui.MUTED : Ui.TEXT);
    }

    /** Hostnames and IPv4 addresses only: the UDP client cannot resolve anything else. */
    private static boolean isAddressLike(String value) {
        return value.matches("[A-Za-z0-9][A-Za-z0-9._-]*") && value.length() <= 253;
    }

    private void setTarget(String ip, boolean syncField) {
        if (ip == null) {
            prefs.edit().remove(KEY_IP).apply();
        } else {
            prefs.edit().putString(KEY_IP, ip).apply();
        }
        if (syncField && addressField != null) {
            suppressAddressWatch = true;
            addressField.setText(ip == null ? "" : ip);
            suppressAddressWatch = false;
        }
        refreshAddress();
    }

    // --------------------------------------------------------------- pairing

    /**
     * One-tap pairing: the phone invents the key, sends it once, and only
     * stores it if the plugin says it accepted it.
     *
     * <p>The first message is unauthenticated by necessity. The plugin accepts
     * it only while it has no key, so this cannot replace an existing pairing;
     * the remaining risk is a race during the very first pairing on a shared
     * LAN, which is acceptable for a reading device at home.
     */
    private void pair() {
        final String ip = prefs.getString(KEY_IP, null);
        if (ip == null) {
            setPairStatus("Set the Kindle address first", true);
            return;
        }
        final String hex = UdpAuth.bytesToHex(UdpAuth.randomKey());
        pairButton.setEnabled(false);
        forgetButton.setEnabled(false);
        setPairStatus("pairing with " + ip + "...", false);
        net.execute(() -> {
            String message;
            boolean failed;
            try {
                String reply = Protocol.pair(ip, hex, 3000);
                if (reply != null && reply.startsWith("ok")) {
                    PageTurnApp.session().saveKey(hex);
                    message = "Paired. Commands are signed with key "
                            + UdpAuth.fingerprint(hex) + ".";
                    failed = false;
                } else if (Protocol.isAuthError(reply)) {
                    message = "The Kindle already has a different key. "
                            + "Choose \"Paired phone - tap to forget\" in the PageTurn menu, "
                            + "then pair again.";
                    failed = true;
                } else {
                    message = "Pairing failed: " + reply;
                    failed = true;
                }
            } catch (IOException e) {
                message = "Pairing failed: " + e.getMessage();
                failed = true;
            }
            final String finalMessage = message;
            final boolean finalFailed = failed;
            ui.post(() -> {
                pairButton.setEnabled(true);
                forgetButton.setEnabled(true);
                refreshPairing();
                setPairStatus(finalMessage, finalFailed);
            });
        });
    }

    private void forgetPairing() {
        PageTurnApp.session().forgetKey();
        refreshPairing();
        setPairStatus("Key removed from this phone. Pair again to send commands.", false);
    }

    private void refreshPairing() {
        if (pairStatus == null) {
            return;
        }
        UdpSession session = PageTurnApp.session();
        boolean paired = session != null && session.hasKey();
        pairButton.setText(paired ? "Re-pair this phone" : "Pair this phone");
        forgetButton.setVisibility(paired ? View.VISIBLE : View.GONE);
        if (!paired) {
            setPairStatus("Commands are unsigned. Anyone on the LAN can turn pages until "
                    + "you pair; the plugin must be running.", true);
        }
    }

    private void setPairStatus(String text, boolean error) {
        if (pairStatus == null) {
            return;
        }
        pairStatus.setTextColor(error ? Ui.ERROR : Ui.MUTED);
        pairStatus.setText(text == null ? "" : text);
    }

    private void scan() {
        if (scanning) {
            return;
        }
        scanning = true;
        foundList.removeAllViews();
        setScanStatus("scanning...", false);
        net.execute(() -> {
            String local = localIpv4();
            String prefix = Protocol.subnetPrefixFrom(local);
            if (prefix == null) {
                ui.post(() -> {
                    scanning = false;
                    setScanStatus("no Wi-Fi IPv4 address", true);
                });
                return;
            }
            List<String> found = Protocol.scan(prefix, SCAN_WINDOW_MS);
            ui.post(() -> {
                scanning = false;
                foundList.removeAllViews();
                if (found.isEmpty()) {
                    setScanStatus("no Kindle answered on " + prefix + "0/24", true);
                    return;
                }
                String current = prefs.getString(KEY_IP, null);
                if (current == null || !found.contains(current)) {
                    // A sweep that finds one device has already answered the
                    // question, so selecting it is not a second decision.
                    setTarget(found.get(0), true);
                }
                setScanStatus(found.size() + " found · tap one to use it", false);
                for (String ip : found) {
                    foundList.addView(deviceRow(ip));
                }
            });
        });
    }

    private View deviceRow(String ip) {
        TextView row = Ui.body(this, ip);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(Ui.dp(this, 52));
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setBackground(Ui.tappableCard(this, 14));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Ui.dp(this, 8);
        row.setLayoutParams(params);
        row.setOnClickListener(v -> {
            setTarget(ip, true);
            setScanStatus("selected " + ip, false);
        });
        return row;
    }

    private void setScanStatus(String text, boolean error) {
        if (scanStatus == null) {
            return;
        }
        boolean empty = text == null || text.isEmpty();
        // Gone rather than invisible: an empty caption still reserved a line of
        // space and left the section looking unfinished.
        scanStatus.setVisibility(empty ? View.GONE : View.VISIBLE);
        scanStatus.setTextColor(error ? Ui.ERROR : Ui.MUTED);
        scanStatus.setText(empty ? "" : text);
    }

    /** First non-loopback IPv4 address, or null. */
    private static String localIpv4() {
        try {
            for (NetworkInterface nif
                    : Collections.list(NetworkInterface.getNetworkInterfaces())) {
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

    // ------------------------------------------------------------- turn pad

    private View padCard(int pad) {
        LinearLayout card = card(pad);
        card.addView(Ui.micro(this, "AXIS"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = Ui.dp(this, 8);
        card.addView(row, rowParams);

        horizontalCell = axisCell("Horizontal", false);
        verticalCell = axisCell("Vertical", true);
        row.addView(horizontalCell, new LinearLayout.LayoutParams(0, Ui.dp(this, 52), 1f));
        LinearLayout.LayoutParams verticalParams = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 52), 1f);
        verticalParams.leftMargin = Ui.dp(this, Ui.GAP);
        row.addView(verticalCell, verticalParams);

        TextView hint = Ui.micro(this,
                "Horizontal suits landscape and page-like gestures; vertical suits one-handed reading.");
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(hint);

        return card;
    }

    private TextView axisCell(String text, boolean vertical) {
        return choiceCell(text, () -> setAxis(vertical));
    }

    private TextView choiceCell(String text, Runnable onTap) {
        TextView cell = Ui.title(this, text);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setOnClickListener(v -> onTap.run());
        return cell;
    }

    private void setAxis(boolean vertical) {
        if (padVertical == vertical) {
            return;
        }
        padVertical = vertical;
        prefs.edit().putBoolean(KEY_PAD_VERTICAL, padVertical).apply();
        refreshAxis();
    }

    private void refreshAxis() {
        if (horizontalCell == null || verticalCell == null) {
            return;
        }
        // The accent marks the active choice here: this screen has no primary
        // action for it to compete with.
        styleChoice(horizontalCell, !padVertical);
        styleChoice(verticalCell, padVertical);
    }

    private void styleChoice(TextView cell, boolean selected) {
        cell.setBackground(selected ? Ui.primarySurface(this) : Ui.secondarySurface(this));
        cell.setTextColor(selected ? Ui.ACCENT_INK : Ui.TEXT);
    }

    // ------------------------------------------------------------------ cwa

    private View cwaCard(int pad) {
        LinearLayout card = card(pad);
        prefField(card, "URL", "https://books.example.dev", KEY_CWA_URL, false, true);
        prefField(card, "User", "username", KEY_CWA_USER, false, true);
        prefField(card, "Password", "password", KEY_CWA_PASS, true, false);
        prefField(card, "Access client ID", "xxxx.access", KEY_CF_ID, false, true);
        prefField(card, "Access client secret", "cfast_...", KEY_CF_SECRET, true, false);

        TextView hint = Ui.micro(this,
                "The service token belongs to the /ingest drop point. Uploads otherwise "
                        + "require the tailnet.");
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(hint);
        return card;
    }

    // ------------------------------------------------------------ bookorbit

    private View bookOrbitCard(int pad) {
        LinearLayout card = card(pad);
        card.addView(Ui.micro(this, "BACKEND"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = Ui.dp(this, 8);
        card.addView(row, rowParams);

        backendCwaCell = choiceCell("CWA", () -> setBackend(BACKEND_CWA));
        backendBookOrbitCell = choiceCell("BookOrbit", () -> setBackend(BACKEND_BOOKORBIT));
        row.addView(backendCwaCell, new LinearLayout.LayoutParams(0, Ui.dp(this, 52), 1f));
        LinearLayout.LayoutParams orbitParams = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 52), 1f);
        orbitParams.leftMargin = Ui.dp(this, Ui.GAP);
        row.addView(backendBookOrbitCell, orbitParams);

        prefField(card, "URL", "https://books.example.dev", KEY_BOOKORBIT_URL, false, true);
        prefField(card, "OPDS user", "username", KEY_BOOKORBIT_USER, false, true);
        prefField(card, "OPDS password", "password", KEY_BOOKORBIT_PASS, true, false);
        prefField(card, "API key", "koreader api key", KEY_BOOKORBIT_API_KEY, true, false);

        TextView hint = Ui.micro(this,
                "Only used when the backend above is BookOrbit: the OPDS account reads "
                        + "the catalogue, the API key reads reading progress.");
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(hint);
        return card;
    }

    private void setBackend(String value) {
        if (backend.equals(value)) {
            return;
        }
        backend = value;
        prefs.edit().putString(KEY_BACKEND, backend).apply();
        refreshBackend();
    }

    private void refreshBackend() {
        if (backendCwaCell == null || backendBookOrbitCell == null) {
            return;
        }
        styleChoice(backendCwaCell, BACKEND_CWA.equals(backend));
        styleChoice(backendBookOrbitCell, !BACKEND_CWA.equals(backend));
    }

    // ----------------------------------------------------------- screenshots

    /**
     * What the Kindle has shared with the lab, newest first.
     *
     * <p>This section is intentionally independent of the audiobook catalog:
     * same host, different route, different auth. Tapping a row downloads the
     * PNG and hands it to whatever image viewer the phone has.
     */
    private View shotsCard(int pad) {
        LinearLayout card = card(pad);
        card.addView(Ui.micro(this, "LATEST FROM THE KINDLE"));

        shotsStatus = Ui.micro(this, "");
        shotsStatus.setPadding(0, Ui.dp(this, 8), 0, 0);
        shotsStatus.setTextColor(Ui.MUTED);
        card.addView(shotsStatus);

        shotsList = new LinearLayout(this);
        shotsList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listParams.topMargin = Ui.dp(this, 8);
        card.addView(shotsList, listParams);

        Button refresh = Ui.secondaryButton(this, "Refresh");
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        refreshParams.topMargin = Ui.dp(this, 12);
        refresh.setOnClickListener(v -> loadShots());
        card.addView(refresh, refreshParams);

        TextView hint = Ui.micro(this,
                "Screenshots the Kindle shared over /shots. Reads are public; the device "
                        + "authenticates the upload with its own token.");
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(hint);
        return card;
    }

    private void loadShots() {
        if (shotsLoading) {
            return;
        }
        final String base = prefs.getString(KEY_CWA_URL, "");
        if (base == null || base.trim().isEmpty()) {
            setShotsStatus("Set the CWA URL above to list screenshots", true);
            return;
        }
        shotsLoading = true;
        setShotsStatus("loading...", false);
        net.execute(() -> {
            List<ShotCatalog.Entry> shots;
            try {
                shots = ShotCatalog.fetch(base);
            } catch (IOException e) {
                ui.post(() -> {
                    shotsLoading = false;
                    setShotsStatus("cannot reach the lab: " + e.getMessage(), true);
                });
                return;
            }
            ui.post(() -> {
                shotsLoading = false;
                renderShots(base, shots);
            });
        });
    }

    private void renderShots(String base, List<ShotCatalog.Entry> shots) {
        if (shotsList == null) {
            return;
        }
        shotsList.removeAllViews();
        if (shots.isEmpty()) {
            setShotsStatus("No screenshots yet", false);
            return;
        }
        setShotsStatus(shots.size() + (shots.size() == 1 ? " screenshot" : " screenshots"), false);
        for (ShotCatalog.Entry shot : shots) {
            shotsList.addView(shotRow(base, shot));
        }
    }

    private View shotRow(String base, ShotCatalog.Entry shot) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 12));
        row.setBackground(Ui.tappableCard(this, 14));

        TextView name = Ui.title(this, shot.name);
        // Screenshot names are long and end in the timestamp that distinguishes
        // them, so the middle is what can be dropped.
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        row.addView(name);

        TextView meta = Ui.micro(this, shot.sizeLabel() + "  ·  " + shot.timeLabel());
        meta.setPadding(0, Ui.dp(this, 4), 0, 0);
        row.addView(meta);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Ui.dp(this, 8);
        row.setLayoutParams(params);
        row.setOnClickListener(v -> openShot(base, shot));
        return row;
    }

    private void openShot(String base, ShotCatalog.Entry shot) {
        setShotsStatus("downloading " + shot.name + "...", false);
        net.execute(() -> {
            File file;
            try {
                file = ShotCatalog.download(base, shot.name, new File(getCacheDir(), "shots"));
            } catch (IOException e) {
                ui.post(() -> setShotsStatus("download failed: " + e.getMessage(), true));
                return;
            }
            ui.post(() -> {
                setShotsStatus("opened " + shot.name, false);
                showImage(file);
            });
        });
    }

    /** Hands the file to the system viewer through a grant-scoped content URI. */
    private void showImage(File file) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", file);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "image/png")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            setShotsStatus("no image viewer installed", true);
        } catch (IllegalArgumentException e) {
            // The provider rejects a path outside its declared roots; that is a
            // bug, and saying so beats a crash in a settings screen.
            setShotsStatus("cannot open the file: " + e.getMessage(), true);
        }
    }

    private void setShotsStatus(String text, boolean error) {
        if (shotsStatus == null) {
            return;
        }
        shotsStatus.setTextColor(error ? Ui.ERROR : Ui.MUTED);
        shotsStatus.setText(text == null ? "" : text);
    }

    private void prefField(LinearLayout card, String caption, String hint, String key,
                           boolean secret, boolean trim) {
        TextView label = Ui.micro(this, caption.toUpperCase(java.util.Locale.ROOT));
        label.setPadding(0, Ui.dp(this, 12), 0, 0);
        card.addView(label);

        EditText input = field(hint, prefs.getString(key, ""));
        if (secret) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        input.addTextChangedListener(new Watcher() {
            @Override
            public void afterTextChanged(Editable s) {
                String value = s.toString();
                prefs.edit().putString(key, trim ? value.trim() : value).apply();
            }
        });
        card.addView(input);
    }

    private EditText field(String hint, String value) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value);
        input.setSingleLine(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.MUTED);
        // The platform underline is drawn in the theme's accent, which is not
        // this palette and reads louder than the value above it. A raised box
        // is the same surface the buttons use.
        input.setBackground(Ui.secondarySurface(this));
        int horizontal = Ui.dp(this, 12);
        int vertical = Ui.dp(this, 10);
        input.setPadding(horizontal, vertical, horizontal, vertical);
        return input;
    }

    /** TextWatcher with only the callback this screen ever needs. */
    private abstract static class Watcher implements TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }
    }
}
