package dev.pageturner.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The timing file written by {@code ops/audiobook/generate.py}.
 *
 * <p>Only what playback needs is read: the audio file name and the sentence
 * units with their start/end times. The chapter list is redundant for this
 * screen — a page range can span chapters and the player seeks by seconds.
 */
final class AudiobookAlignment {

    private static final int SCHEMA = 1;
    private static final String DEFAULT_AUDIO = "audio.m4b";

    final String title;
    final String audioName;
    final List<Unit> units;

    static final class Unit {
        final int index;
        final String text;
        final double start;
        final double end;

        Unit(int index, String text, double start, double end) {
            this.index = index;
            this.text = text;
            this.start = start;
            this.end = end;
        }

        long startMs() {
            return Math.round(start * 1000.0);
        }

        long endMs() {
            return Math.round(end * 1000.0);
        }
    }

    private AudiobookAlignment(String title, String audioName, List<Unit> units) {
        this.title = title;
        this.audioName = audioName;
        this.units = units;
    }

    static AudiobookAlignment load(File file) throws IOException {
        JSONObject json;
        try {
            json = new JSONObject(read(file));
        } catch (JSONException e) {
            throw new IOException("unparsable alignment.json: " + e.getMessage(), e);
        }

        int schema = json.optInt("schema", 0);
        if (schema != SCHEMA) {
            throw new IOException("alignment.json schema " + schema + ", expected " + SCHEMA);
        }

        JSONArray array = json.optJSONArray("units");
        if (array == null) {
            throw new IOException("alignment.json has no units");
        }
        List<Unit> units = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) {
                continue;
            }
            units.add(new Unit(
                    item.optInt("index", units.size()),
                    item.optString("text", ""),
                    item.optDouble("start", 0),
                    item.optDouble("end", 0)));
        }
        if (units.isEmpty()) {
            throw new IOException("alignment.json has no units");
        }

        JSONObject book = json.optJSONObject("book");
        JSONObject audio = json.optJSONObject("audio");
        return new AudiobookAlignment(
                book == null ? "" : book.optString("title", ""),
                audio == null ? DEFAULT_AUDIO : audio.optString("file", DEFAULT_AUDIO),
                units);
    }

    /** Unit texts in order, for {@link dev.pageturner.core.PageMatcher}. */
    List<String> texts() {
        List<String> texts = new ArrayList<>(units.size());
        for (Unit unit : units) {
            texts.add(unit.text);
        }
        return texts;
    }

    /** Index of the unit being spoken at {@code positionMs}. */
    int unitAt(long positionMs) {
        int low = 0;
        int high = units.size() - 1;
        int found = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (units.get(mid).startMs() <= positionMs) {
                found = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return found;
    }

    private static String read(File file) throws IOException {
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                text.append(buffer, 0, count);
            }
        }
        return text.toString();
    }
}
