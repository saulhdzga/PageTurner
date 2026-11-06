package dev.pageturner.core;

import org.json.JSONObject;

/**
 * The words visible on the Kindle's current page, from the {@code text}
 * command.
 *
 * <p>The reply is single-line JSON: the plugin replaces control characters
 * with spaces before quoting. Missing fields degrade to empty strings and
 * zero, matching {@link KindleStatus}.
 */
public final class PageText {

    public final int page;
    public final int pages;
    public final int chars;
    public final String pos0;
    public final String pos1;
    public final String text;

    private PageText(int page, int pages, int chars, String pos0, String pos1, String text) {
        this.page = page;
        this.pages = pages;
        this.chars = chars;
        this.pos0 = pos0;
        this.pos1 = pos1;
        this.text = text;
    }

    public static PageText fromJson(JSONObject json) {
        return new PageText(
                json.optInt("page", 0),
                json.optInt("pages", 0),
                json.optInt("chars", 0),
                json.optString("pos0", ""),
                json.optString("pos1", ""),
                json.optString("text", ""));
    }

    public boolean isEmpty() {
        return text.trim().isEmpty();
    }

    @Override
    public String toString() {
        return "page " + page + "/" + pages + " (" + chars + " chars)";
    }
}
