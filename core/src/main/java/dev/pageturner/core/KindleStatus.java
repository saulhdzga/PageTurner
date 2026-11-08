package dev.pageturner.core;

import org.json.JSONObject;

/**
 * A snapshot of the Kindle's reading state, from the {@code status} command.
 *
 * <p>{@link #battery} and {@link #light} are {@code -1} when the device cannot
 * report them; that is the plugin's "unknown", not a real reading.
 *
 * <p>{@link #title}, {@link #charging}, {@link #screen} and {@link #version}
 * were added for the heartbeat. A plugin that predates them answers without
 * those keys, so they default to empty/false and no caller has to special-case
 * an old build.
 */
public final class KindleStatus {

    public final boolean inBook;
    public final String book;
    /** Document metadata title, empty on a plugin that does not report one. */
    public final String title;
    public final int page;
    public final int pages;
    public final int percent;
    public final int battery;
    /** On external power: actively charging or already full. */
    public final boolean charging;
    public final int light;
    /** {@code "awake"}, {@code "sleeping"}, or empty on an old plugin. */
    public final String screen;
    /** Plugin build string, empty on an old plugin. */
    public final String version;

    private KindleStatus(boolean inBook, String book, String title, int page, int pages,
                         int percent, int battery, boolean charging, int light,
                         String screen, String version) {
        this.inBook = inBook;
        this.book = book;
        this.title = title;
        this.page = page;
        this.pages = pages;
        this.percent = percent;
        this.battery = battery;
        this.charging = charging;
        this.light = light;
        this.screen = screen;
        this.version = version;
    }

    /**
     * Reads a status reply.
     *
     * <p>Only {@code opt*} accessors are used, so a missing field degrades to a
     * default instead of throwing.
     */
    public static KindleStatus fromJson(JSONObject json) {
        return new KindleStatus(
                json.optBoolean("in_book", false),
                json.optString("book", ""),
                json.optString("title", ""),
                json.optInt("page", 0),
                json.optInt("pages", 0),
                json.optInt("percent", 0),
                json.optInt("battery", -1),
                json.optBoolean("charging", false),
                json.optInt("light", -1),
                json.optString("screen", ""),
                json.optString("version", ""));
    }

    /** True only when the plugin explicitly reported the screensaver. */
    public boolean isSleeping() {
        return "sleeping".equalsIgnoreCase(screen);
    }

    /**
     * True only when the plugin explicitly reported the screen on.
     *
     * <p>An old plugin reports no screen at all, which is neither state: the
     * heartbeat must leave the session alone rather than invent a wake.
     */
    public boolean isAwake() {
        return "awake".equalsIgnoreCase(screen);
    }

    /** The metadata title when the plugin sent one, else the file name. */
    public String title() {
        if (title != null && !title.trim().isEmpty()) {
            return title.trim();
        }
        int slash = book.lastIndexOf('/');
        return slash >= 0 ? book.substring(slash + 1) : book;
    }

    @Override
    public String toString() {
        if (!inBook) {
            return "no book open";
        }
        return title() + " " + page + "/" + pages + " (" + percent + "%)";
    }
}
