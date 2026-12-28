package dev.pageturner.app;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import dev.pageturner.core.UdpAuth;

/**
 * Receives pushes sent by the Kindle plugin: selection jumps and explicit
 * phone-playback commands.
 *
 * <p>Every other exchange has the phone as the client. These are the
 * opposite direction: the reader taps "Start audiobook here" or invokes a
 * KOReader gesture, and the plugin sends one datagram to this listener. The
 * socket only exists while a read-along screen is open; there is no always-on
 * port.
 *
 * <p>A fixed port makes the address in {@code listen <port>} predictable, which
 * is what lets the emulator forward it. The outbound client uses a fresh
 * ephemeral socket per request, so the two never collide.
 *
 * <p>Authentication mirrors the plugin's: when a key is paired only a correctly
 * signed datagram with a fresh counter is accepted, and a packet that claims to
 * be {@code pt1} but does not parse is dropped rather than treated as a plain
 * command.
 */
final class SeekListener implements Closeable {

    /** Listener port advertised by {@code listen}. */
    static final int PORT = 9190;

    private static final String TAG = "PageTurner/media";
    /** A selection is a sentence or two; anything larger is not this protocol. */
    private static final int MAX_DATAGRAM = 8192;
    private static final String SEEK_PREFIX = "seek ";
    private static final String MEDIA_PREFIX = "media ";

    /** One parsed selection push; the activity decides where to seek. */
    static final class Seek {
        final int page;
        final String pos0;
        final String pos1;
        final String text;

        Seek(int page, String pos0, String pos1, String text) {
            this.page = page;
            this.pos0 = pos0;
            this.pos1 = pos1;
            this.text = text;
        }
    }

    /** One parsed playback push. Only {@code play} and {@code pause} are valid. */
    static final class Media {
        final String action;

        Media(String action) {
            this.action = action;
        }
    }

    interface Handler {
        /** Called on the listener thread; the activity must post to its UI. */
        void onSeek(Seek push);

        /** Called on the listener thread; the activity must post to its UI. */
        void onMedia(Media push);
    }

    /** Null when this phone has no pairing key: pushes are accepted unsigned. */
    private final byte[] key;
    private final Handler handler;
    private final UdpAuth.ReplayWindow replays = new UdpAuth.ReplayWindow();
    private DatagramSocket socket;
    private volatile boolean running;

    SeekListener(byte[] key, Handler handler) {
        this.key = key;
        this.handler = handler;
    }

    /** Opens the socket and starts the reader thread; false when the port is taken. */
    boolean start() {
        try {
            socket = new DatagramSocket(PORT);
            // A one-second receive timeout is what lets close() stop the loop
            // without an interrupt or a second socket.
            socket.setSoTimeout(1000);
        } catch (SocketException e) {
            socket = null;
            Log.w(TAG, "read-along: selection listener unavailable on " + PORT
                    + " (" + e.getMessage() + ")");
            return false;
        }
        running = true;
        Thread reader = new Thread(this::loop, "pageturn-seek");
        reader.setDaemon(true);
        reader.start();
        Log.i(TAG, "read-along: selection listener on " + PORT
                + (key == null ? " (unsigned)" : " (signed)"));
        return true;
    }

    boolean running() {
        return running;
    }

    int port() {
        return socket == null ? PORT : socket.getLocalPort();
    }

    private void loop() {
        // The field is cleared by close(); receive on the instance captured here
        // so closing the socket mid-receive cannot become a null dereference.
        final DatagramSocket open = socket;
        if (open == null) {
            return;
        }
        byte[] buffer = new byte[MAX_DATAGRAM];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                open.receive(packet);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "read-along: selection listener failed: " + e.getMessage());
                }
                break;
            }
            handle(packet);
        }
    }

    private void handle(DatagramPacket packet) {
        String host = packet.getAddress() == null
                ? "?" : packet.getAddress().getHostAddress();
        String wire = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                StandardCharsets.UTF_8).trim();
        String payload;
        if (key != null) {
            UdpAuth.Envelope envelope = UdpAuth.parseEnvelope(wire);
            if (envelope == null) {
                Log.w(TAG, "read-along: push dropped from " + host
                        + ": unsigned or malformed, and this phone is paired");
                return;
            }
            if (!UdpAuth.verify(key, envelope)) {
                Log.w(TAG, "read-along: push dropped from " + host
                        + ": bad MAC, counter " + envelope.counter);
                return;
            }
            if (!replays.accept(host, envelope.counter)) {
                Log.w(TAG, "read-along: push dropped from " + host
                        + ": replayed counter " + envelope.counter);
                return;
            }
            payload = envelope.payload;
        } else {
            if (wire.startsWith("pt1")) {
                Log.w(TAG, "read-along: signed push dropped from " + host
                        + ": this phone has no key");
                return;
            }
            payload = wire;
        }
        if (payload.startsWith(SEEK_PREFIX)) {
            Seek push = parse(payload.substring(SEEK_PREFIX.length()));
            if (push == null) {
                Log.w(TAG, "read-along: unparsable seek from " + host);
                return;
            }
            handler.onSeek(push);
            return;
        }
        if (payload.startsWith(MEDIA_PREFIX)) {
            String action = payload.substring(MEDIA_PREFIX.length()).trim();
            if (!"play".equals(action) && !"pause".equals(action)) {
                Log.w(TAG, "read-along: invalid media action from " + host + ": "
                        + preview(action));
                return;
            }
            Log.i(TAG, "read-along: media " + action + " received from " + host);
            handler.onMedia(new Media(action));
            return;
        }
        Log.w(TAG, "read-along: unexpected datagram from " + host + ": "
                + preview(payload));
    }

    /** Parses {@code {"page":12,"pos0":"...","pos1":"...","text":"..."}}. */
    private static Seek parse(String json) {
        try {
            JSONObject object = new JSONObject(json);
            String text = object.optString("text", "").trim();
            if (text.isEmpty()) {
                return null;
            }
            return new Seek(
                    object.optInt("page", 0),
                    object.optString("pos0", ""),
                    object.optString("pos1", ""),
                    text);
        } catch (JSONException e) {
            return null;
        }
    }

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 80 ? text : text.substring(0, 80) + "...";
    }

    @Override
    public void close() {
        running = false;
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }
}
