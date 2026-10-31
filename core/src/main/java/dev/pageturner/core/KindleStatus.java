package dev.pageturner.core;

import org.json.JSONObject;

/**
 * A snapshot of the Kindle's reading state, from the {@code status} command.
 *
 * <p>{@link #battery} and {@link #light} are {@code -1} when the device cannot
 * report them; that is the plugin's "unknown", not a real reading.
 */
public final class KindleStatus {

    public final boolean inBook;
    public final String book;
    public final int page;
    public final int pages;
    public final int percent;
    public final int battery;
    public final int light;

    private KindleStatus(boolean inBook, String book, int page, int pages,
                         int percent, int battery, int light) {
        this.inBook = inBook;
        this.book = book;
        this.page = page;
        this.pages = pages;
        this.percent = percent;
        this.battery = battery;
        this.light = light;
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
                json.optInt("page", 0),
                json.optInt("pages", 0),
                json.optInt("percent", 0),
                json.optInt("battery", -1),
                json.optInt("light", -1));
    }

    public String title() {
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
