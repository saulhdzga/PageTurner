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
    /** Primary language subtag of the source EPUB, e.g. {@code en} or {@code es}. */
    final String language;
    final String audioName;
    final List<Unit> units;
    /** Narration rate of the source audio, for the speed control's label. */
    final int wordsPerMinute;
    /**
     * True when every unit carries chapter and paragraph coordinates.
     *
     * <p>The production renderer writes them; hand-written fixtures and older
     * alignments may not. Without them a resume can still pick the closest
     * sentence, but it must not pretend to know where a paragraph starts.
     */
    final boolean hasParagraphs;

    static final class Unit {
        final int index;
        final String text;
        final double start;
        final double end;
        /** Chapter and paragraph coordinates, or -1 when the file omits them. */
        final int chapter;
        final int paragraph;

        Unit(int index, String text, double start, double end, int chapter, int paragraph) {
            this.index = index;
            this.text = text;
            this.start = start;
            this.end = end;
            this.chapter = chapter;
            this.paragraph = paragraph;
        }

        long startMs() {
            return Math.round(start * 1000.0);
        }

        long endMs() {
            return Math.round(end * 1000.0);
        }
    }

    private AudiobookAlignment(String title, String language, String audioName,
                               List<Unit> units, boolean hasParagraphs) {
        this.title = title;
        this.language = language;
        this.audioName = audioName;
        this.units = units;
        this.hasParagraphs = hasParagraphs;
        this.wordsPerMinute = countWordsPerMinute(units);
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
        boolean hasParagraphs = true;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) {
                continue;
            }
            int chapter = item.optInt("chapter", -1);
            int paragraph = item.optInt("paragraph", -1);
            if (chapter < 0 || paragraph < 0) {
                hasParagraphs = false;
            }
            units.add(new Unit(
                    item.optInt("index", units.size()),
                    item.optString("text", ""),
                    item.optDouble("start", 0),
                    item.optDouble("end", 0),
                    chapter,
                    paragraph));
        }
        if (units.isEmpty()) {
            throw new IOException("alignment.json has no units");
        }

        JSONObject book = json.optJSONObject("book");
        JSONObject audio = json.optJSONObject("audio");
        return new AudiobookAlignment(
                book == null ? "" : book.optString("title", ""),
                book == null ? "" : book.optString("language", ""),
                audio == null ? DEFAULT_AUDIO : audio.optString("file", DEFAULT_AUDIO),
                units,
                hasParagraphs);
    }

    /** Unit texts in order, for {@link dev.pageturner.core.PageMatcher}. */
    List<String> texts() {
        List<String> texts = new ArrayList<>(units.size());
        for (Unit unit : units) {
            texts.add(unit.text);
        }
        return texts;
    }

    long[] startTimesMs() {
        long[] starts = new long[units.size()];
        for (int i = 0; i < units.size(); i++) {
            starts[i] = units.get(i).startMs();
        }
        return starts;
    }

    long[] endTimesMs() {
        long[] ends = new long[units.size()];
        for (int i = 0; i < units.size(); i++) {
            ends[i] = units.get(i).endMs();
        }
        return ends;
    }

    /**
     * Paragraph identity per unit, or {@code null} when the alignment has no
     * paragraph coordinates.
     *
     * <p>Chapter and paragraph are separate counters, so they are packed into
     * one key: comparing the pair as a whole is exactly what
     * {@link dev.pageturner.core.Resume} needs to find a paragraph boundary.
     */
    long[] paragraphKeys() {
        if (!hasParagraphs) {
            return null;
        }
        long[] keys = new long[units.size()];
        for (int i = 0; i < units.size(); i++) {
            Unit unit = units.get(i);
            keys[i] = ((long) unit.chapter << 32) | (unit.paragraph & 0xffffffffL);
        }
        return keys;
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

    /**
     * Ordinal of a unit inside its paragraph, or -1 when the file has no
     * paragraph coordinates.
     *
     * <p>The alignment numbers units globally but never numbers sentences
     * within a paragraph. The two coordinates the renderer does write are
     * enough to derive it: paragraph members are contiguous, so scanning back
     * while the pair matches counts the sentences the listener already heard
     * in this paragraph. Indices stay 0-based, matching {@code chapter} and
     * {@code paragraph} in the file.
     */
    int sentenceOrdinal(int index) {
        if (!hasParagraphs || index < 0 || index >= units.size()) {
            return -1;
        }
        Unit target = units.get(index);
        int first = index;
        while (first > 0) {
            Unit previous = units.get(first - 1);
            if (previous.chapter != target.chapter || previous.paragraph != target.paragraph) {
                break;
            }
            first--;
        }
        return index - first;
    }

    /**
     * Words per minute of the narration itself, ignoring any playback rate.
     *
     * <p>Only used to tell the listener how fast the book is being read, so a
     * whitespace split over the unit texts is accurate enough; the alignment
     * carries no word-level timings to do better.
     */
    private static int countWordsPerMinute(List<Unit> units) {
        int words = 0;
        for (Unit unit : units) {
            if (unit.text == null) {
                continue;
            }
            String text = unit.text.trim();
            if (text.isEmpty()) {
                continue;
            }
            words += text.split("\\s+").length;
        }
        if (units.isEmpty() || words == 0) {
            return 0;
        }
        double minutes = (units.get(units.size() - 1).end - units.get(0).start) / 60.0;
        if (minutes <= 0) {
            return 0;
        }
        return (int) Math.round(words / minutes);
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
