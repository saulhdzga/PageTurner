package dev.pageturner.app;

import android.app.Application;
import android.content.SharedPreferences;

import dev.pageturner.core.Protocol;

/**
 * Installs the UDP key before any activity can send a command.
 *
 * <p>Doing it here instead of in each activity means every screen that reaches
 * the Kindle signs with the same counter, even when an activity is recreated.
 */
public final class PageTurnApp extends Application {

    private static UdpSession session;

    @Override
    public void onCreate() {
        super.onCreate();
        SharedPreferences prefs = getSharedPreferences(UdpSession.PREFS, MODE_PRIVATE);
        session = new UdpSession(prefs);
        Protocol.setAuth(session);
    }

    static UdpSession session() {
        return session;
    }
}
