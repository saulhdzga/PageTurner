package dev.pageturner.app;

import android.content.SharedPreferences;

import dev.pageturner.core.Protocol;
import dev.pageturner.core.UdpAuth;

/**
 * The phone side of the pairing key: storage and the monotonic counter.
 *
 * <p>The key lives in the same preferences as the Kindle address. The counter
 * is started a window above the persisted value after a process restart: the
 * previous process may have issued up to a persist interval of counters it
 * never wrote, and the plugin may already have accepted them. Reusing one of
 * those would look exactly like a replay.
 */
final class UdpSession implements Protocol.Auth {

    static final String PREFS = "pageturn";
    static final String KEY_UDP_KEY = "kindle_udp_key";
    static final String KEY_UDP_COUNTER = "kindle_udp_counter";

    /** Writes are cheap but not free; 32 datagrams is a few minutes of reading. */
    private static final int PERSIST_EVERY = 32;

    private final SharedPreferences prefs;
    /** Last counter handed out, or -1 before the first load. */
    private long counter = -1;
    private long persisted;

    UdpSession(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    @Override
    public byte[] key() {
        String hex = prefs.getString(KEY_UDP_KEY, null);
        return UdpAuth.isKeyHex(hex) ? UdpAuth.hexToBytes(hex) : null;
    }

    @Override
    public synchronized long nextCounter() {
        if (counter < 0) {
            persisted = prefs.getLong(KEY_UDP_COUNTER, 0L);
            counter = persisted + UdpAuth.WINDOW;
        }
        counter++;
        if (counter - persisted >= PERSIST_EVERY) {
            persist(counter);
        }
        return counter;
    }

    boolean hasKey() {
        return UdpAuth.isKeyHex(prefs.getString(KEY_UDP_KEY, null));
    }

    /** First eight hex characters, for a settings label and a log line. */
    String fingerprint() {
        return UdpAuth.fingerprint(prefs.getString(KEY_UDP_KEY, null));
    }

    /**
     * Stores a key the plugin has just accepted.
     *
     * <p>The counter restarts at zero because the plugin reset its own
     * high-water mark while pairing.
     */
    synchronized void saveKey(String hex) {
        prefs.edit()
                .putString(KEY_UDP_KEY, hex)
                .putLong(KEY_UDP_COUNTER, 0L)
                .apply();
        counter = 0;
        persisted = 0;
    }

    /** Forgets the key locally; the plugin keeps its copy and will re-pair. */
    synchronized void forgetKey() {
        prefs.edit()
                .remove(KEY_UDP_KEY)
                .remove(KEY_UDP_COUNTER)
                .apply();
        counter = -1;
        persisted = 0;
    }

    private void persist(long value) {
        prefs.edit().putLong(KEY_UDP_COUNTER, value).apply();
        persisted = value;
    }
}
