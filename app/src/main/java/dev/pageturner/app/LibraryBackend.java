package dev.pageturner.app;

import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * Resolves which server owns the catalogue and reading progress.
 *
 * <p>BookOrbit is the reading authority. An explicit {@code backend} preference
 * always wins. When it was never written, existing installs keep working: a
 * configured BookOrbit address selects BookOrbit, and a CWA-only install stays
 * on CWA.
 */
final class LibraryBackend {

    static final String CWA = "cwa";
    static final String BOOKORBIT = "bookorbit";

    private static final String KEY_BACKEND = "backend";
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CWA_USER = "cwa_user";
    private static final String KEY_BOOKORBIT_URL = "bookorbit_url";
    private static final String KEY_BOOKORBIT_USER = "bookorbit_user";

    private LibraryBackend() {
    }

    static boolean isBookOrbit(SharedPreferences prefs) {
        String value = prefs.getString(KEY_BACKEND, "");
        if (value != null && !value.trim().isEmpty()) {
            return BOOKORBIT.equalsIgnoreCase(value.trim());
        }
        String url = prefs.getString(KEY_BOOKORBIT_URL, "");
        return url != null && !url.trim().isEmpty();
    }

    static String name(SharedPreferences prefs) {
        return isBookOrbit(prefs) ? "BookOrbit" : "CWA";
    }

    static String cwaKey(SharedPreferences prefs) {
        return LibraryCache.key(
                prefs.getString(KEY_CWA_URL, ""),
                prefs.getString(KEY_CWA_USER, ""));
    }

    static String bookOrbitKey(SharedPreferences prefs) {
        return LibraryCache.key(BOOKORBIT,
                prefs.getString(KEY_BOOKORBIT_URL, ""),
                prefs.getString(KEY_BOOKORBIT_USER, ""));
    }

    static String activeKey(SharedPreferences prefs) {
        return isBookOrbit(prefs) ? bookOrbitKey(prefs) : cwaKey(prefs);
    }

    /**
     * Cache identities worth keeping: every configured backend plus the active
     * one. Switching backends must not wipe the other backend's offline library,
     * while a changed URL or account still drops its old file.
     */
    static Set<String> configuredKeys(SharedPreferences prefs) {
        Set<String> keys = new HashSet<>();
        String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        String cwaUser = prefs.getString(KEY_CWA_USER, "");
        if ((cwaUrl != null && !cwaUrl.trim().isEmpty())
                || (cwaUser != null && !cwaUser.trim().isEmpty())) {
            keys.add(cwaKey(prefs));
        }
        String orbitUrl = prefs.getString(KEY_BOOKORBIT_URL, "");
        String orbitUser = prefs.getString(KEY_BOOKORBIT_USER, "");
        if ((orbitUrl != null && !orbitUrl.trim().isEmpty())
                || (orbitUser != null && !orbitUser.trim().isEmpty())) {
            keys.add(bookOrbitKey(prefs));
        }
        keys.add(activeKey(prefs));
        return keys;
    }
}
