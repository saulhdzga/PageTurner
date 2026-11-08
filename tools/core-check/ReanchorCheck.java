package dev.pageturner.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Plain {@code javac} harness for the pure re-anchoring logic.
 *
 * <p>This project has no JUnit and deliberately does not add one. Run it with
 * {@code tools/test-core.sh}; the script compiles the two core classes plus
 * this file and executes {@code main}. A failed check prints FAIL with the
 * expectation and exits non-zero, so it can gate a commit like any test.
 *
 * <p>What it covers: the windowed exact search, the windowed approximate
 * search and its confidence, the decision policy in every branch, and a short
 * simulated drift that must converge instead of oscillating.
 */
public final class ReanchorCheck {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        windowSearch();
        policy();
        seekPlacement();
        driftConvergesWithoutLooping();
        System.out.println();
        System.out.println(failures == 0
                ? "PASS " + checks + " checks"
                : "FAIL " + failures + " of " + checks + " checks");
        if (failures > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------ window search

    private static void windowSearch() {
        List<String> texts = units(100);
        PageMatcher matcher = PageMatcher.of(texts);

        String page = pageText(texts, 20, 22);
        PageMatcher.Range exact = matcher.locateRange(page, 10, 30);
        check("windowed exact: found", exact != null);
        if (exact != null) {
            check("windowed exact: first unit", exact.firstUnit == 20);
            check("windowed exact: last unit", exact.lastUnit == 22);
            check("windowed exact: confidence 1.0", exact.confidence == 1.0);
            check("windowed exact: not approximate", !exact.approximate);
        }

        PageMatcher.Range outside = matcher.locateRange(page, 30, 50);
        check("windowed exact: same page outside window is not found", outside == null);

        PageMatcher.Range global = matcher.locateRange(page);
        check("global exact: still finds the page", global != null && global.firstUnit == 20);

        // A heading the narration skipped makes the prefix exact search fail.
        String withHeading = "Ilustracion " + page;
        PageMatcher.Range approximate = matcher.locateRange(withHeading, 10, 30);
        check("windowed approximate: found", approximate != null);
        if (approximate != null) {
            check("windowed approximate: flagged approximate", approximate.approximate);
            check("windowed approximate: correct unit", approximate.firstUnit == 20);
            check("windowed approximate: confidence >= 0.65", approximate.confidence >= 0.65);
        }

        PageMatcher.Range approximateOutside =
                matcher.locateRange(withHeading, 40, 60);
        check("windowed approximate: outside window is not found", approximateOutside == null);

        // Corrupt two of every eight page words so no skip alignment can hide
        // them; the best window then scores 6/8 = 0.75.
        String weak = corruptedPage(20, 22);
        PageMatcher.Range weakMatch = matcher.locateRange(weak, 10, 30);
        check("windowed approximate: weak match is returned", weakMatch != null);
        if (weakMatch != null) {
            check("windowed approximate: weak confidence ~0.75",
                    Math.abs(weakMatch.confidence - 0.75) < 0.01);
        }

        check("empty page: no match", matcher.locateRange("", 0, 99) == null);
        check("empty window: no match", matcher.locateRange(page, 5, 4) == null);
        check("unit count window bounds", Reanchor.windowFrom(5) == 0
                && Reanchor.windowTo(95, 100) == 99
                && Reanchor.windowFrom(50) == 40
                && Reanchor.windowTo(50, 100) == 60);
    }

    // ----------------------------------------------------------------- policy

    private static void policy() {
        long never = Long.MAX_VALUE;

        decision("no match", Reanchor.decide(20, 22, null, never, -1),
                Reanchor.Action.NONE);

        decision("inside current page", Reanchor.decide(20, 22, range(20, 22, 1.0), never, -1),
                Reanchor.Action.NONE);
        decision("overlaps current page", Reanchor.decide(20, 22, range(18, 21, 1.0), never, -1),
                Reanchor.Action.NONE);

        decision("ahead", Reanchor.decide(20, 22, range(23, 25, 1.0), never, -1),
                Reanchor.Action.SEEK_FORWARD);

        decision("behind within cap", Reanchor.decide(20, 22, range(15, 18, 0.95), never, -1),
                Reanchor.Action.SEEK_BACK);
        decision("behind at cap edge", Reanchor.decide(20, 22, range(8, 10, 0.95), never, -1),
                Reanchor.Action.SEEK_BACK);
        decision("behind past cap", Reanchor.decide(20, 22, range(7, 9, 1.0), never, -1),
                Reanchor.Action.NONE);
        decision("weak backward match", Reanchor.decide(20, 22, range(15, 18, 0.75), never, -1),
                Reanchor.Action.NONE);
        decision("low confidence forward", Reanchor.decide(20, 22, range(23, 25, 0.5), never, -1),
                Reanchor.Action.NONE);
        decision("repeat backward inside cooldown",
                Reanchor.decide(20, 22, range(15, 18, 0.95), 5_000, 15),
                Reanchor.Action.NONE);
        decision("repeat backward after cooldown",
                Reanchor.decide(20, 22, range(15, 18, 0.95),
                        Reanchor.BACK_COOLDOWN_MS + 1, 15),
                Reanchor.Action.SEEK_BACK);
        decision("forward is never blocked by a previous backward",
                Reanchor.decide(20, 22, range(23, 25, 1.0), 1_000, 15),
                Reanchor.Action.SEEK_FORWARD);

        Reanchor.Decision back = Reanchor.decide(20, 22, range(15, 18, 0.95), never, -1);
        check("decision carries target unit", back.targetUnit == 15);
        check("decision carries confidence", back.confidence == 0.95);
        check("decision carries reason", back.reason != null && !back.reason.isEmpty());
        check("corrected is true only for a seek", back.corrected()
                && !Reanchor.decide(20, 22, null, never, -1).corrected());
    }

    // ------------------------------------------------------- seek placement

    /**
     * The defect this models: a selection seek lands on one sentence, the page
     * still shows a whole screen of text, and the old code treated the
     * sentence as the page. The decision after the next page turn then looked
     * like a forward drift and skipped the rest of the page.
     */
    private static void seekPlacement() {
        // Inside the displayed page: the page's range replaces the seek's, so
        // the turn loop cannot advance when the selected sentence ends.
        Reanchor.SeekPlacement inside = Reanchor.placeSeek(
                18, 20, range(12, 25, 1.0), 100);
        check("seek inside page: fit", inside.fit == Reanchor.SeekFit.INSIDE_PAGE);
        check("seek inside page: adopts page start", inside.firstUnit == 12);
        check("seek inside page: adopts page end", inside.lastUnit == 25);
        check("seek inside page: adoptPageRange", inside.adoptPageRange());
        check("seek inside page: audio not authoritative", !inside.audioAuthoritative());

        Reanchor.SeekPlacement edge = Reanchor.placeSeek(
                12, 14, range(12, 25, 1.0), 100);
        check("seek at page start is inside", edge.fit == Reanchor.SeekFit.INSIDE_PAGE
                && edge.firstUnit == 12 && edge.lastUnit == 25);

        // The selection is before the displayed page. A deliberate seek wins:
        // the audio range stays, sized to one page so the turn loop keeps its
        // cadence instead of firing after the selected sentence.
        Reanchor.SeekPlacement before = Reanchor.placeSeek(
                5, 7, range(12, 25, 1.0), 100);
        check("seek before page: fit", before.fit == Reanchor.SeekFit.BEFORE_PAGE);
        check("seek before page: keeps sought start", before.firstUnit == 5);
        check("seek before page: page-sized end", before.lastUnit == 18);
        check("seek before page: audio authoritative", before.audioAuthoritative());
        check("seek before page: does not adopt the page",
                !before.adoptPageRange());

        // After the page: the same rule applies in the other direction.
        Reanchor.SeekPlacement after = Reanchor.placeSeek(
                40, 42, range(12, 25, 1.0), 100);
        check("seek after page: fit", after.fit == Reanchor.SeekFit.AFTER_PAGE);
        check("seek after page: keeps sought start", after.firstUnit == 40);
        check("seek after page: page-sized end", after.lastUnit == 53);
        check("seek after page: audio authoritative", after.audioAuthoritative());

        // A page-shaped range never runs past the audiobook, nor shrinks below
        // the selection itself.
        Reanchor.SeekPlacement clamped = Reanchor.placeSeek(
                95, 96, range(20, 25, 1.0), 100);
        check("seek near end: clamped to unit count",
                clamped.fit == Reanchor.SeekFit.AFTER_PAGE
                        && clamped.lastUnit == 99);
        Reanchor.SeekPlacement one = Reanchor.placeSeek(
                30, 30, range(10, 10, 1.0), 100);
        check("one-unit page: keeps single sought unit",
                one.fit == Reanchor.SeekFit.AFTER_PAGE
                        && one.firstUnit == 30 && one.lastUnit == 30);

        Reanchor.SeekPlacement noPage = Reanchor.placeSeek(18, 20, null, 100);
        check("seek without page: fit", noPage.fit == Reanchor.SeekFit.NO_PAGE);
        check("seek without page: keeps the selection range",
                noPage.firstUnit == 18 && noPage.lastUnit == 20);
        check("seek without page: audio authoritative", noPage.audioAuthoritative());

        // The suppression window: exactly one automatic correction is muted,
        // and only while it is recent.
        check("correction muted right after the seek",
                Reanchor.muteCorrection(0, 0));
        check("correction muted just inside the window",
                Reanchor.muteCorrection(Reanchor.SEEK_SUPPRESS_MS - 1, 0));
        check("correction allowed at the window edge",
                !Reanchor.muteCorrection(Reanchor.SEEK_SUPPRESS_MS, 0));
        check("correction allowed after the window",
                !Reanchor.muteCorrection(Reanchor.SEEK_SUPPRESS_MS + 5_000, 0));
        check("second correction allowed inside the window",
                !Reanchor.muteCorrection(2_000, 1));
        check("no seek means no suppression",
                !Reanchor.muteCorrection(-1, 0));

        // The page search around a seek must be wide enough for a full page
        // and clamped to the book.
        check("seek window clamps at the start", Reanchor.seekWindowFrom(5) == 0);
        check("seek window clamps at the end",
                Reanchor.seekWindowTo(90, 100) == 99);
        check("seek window is wider than the drift window",
                Reanchor.seekWindowFrom(100) == 100 - Reanchor.SEEK_PAGE_RADIUS
                        && Reanchor.seekWindowTo(100, 1_000) == 140);
        check("empty book has no seek window", Reanchor.seekWindowTo(10, 0) == -1);
    }

    // ----------------------------------------------------------- drift loop

    /**
     * Plays the drift a fake Kindle will produce: the page text moves ahead,
     * comes back, repeats, then jumps ahead again. Each correction must move
     * to the served page, and a repeated page must not produce a second seek.
     */
    private static void driftConvergesWithoutLooping() {
        List<String> texts = units(120);
        PageMatcher matcher = PageMatcher.of(texts);

        int first = 50;
        int last = 52;
        long sinceBack = Long.MAX_VALUE;
        int lastBackTarget = -1;

        int[][] script = {
                {50, 52}, {53, 55}, {50, 52}, {50, 52},
                {56, 58}, {56, 58}, {53, 55}, {53, 55},
        };
        Reanchor.Action[] expected = {
                Reanchor.Action.NONE,
                Reanchor.Action.SEEK_FORWARD,
                Reanchor.Action.SEEK_BACK,
                Reanchor.Action.NONE,
                Reanchor.Action.SEEK_FORWARD,
                Reanchor.Action.NONE,
                Reanchor.Action.SEEK_BACK,
                Reanchor.Action.NONE,
        };

        for (int i = 0; i < script.length; i++) {
            int targetFirst = script[i][0];
            int targetLast = script[i][1];
            int from = Reanchor.windowFrom(first);
            int to = Reanchor.windowTo(last, matcher.unitCount());
            PageMatcher.Range match = matcher.locateRange(
                    pageText(texts, targetFirst, targetLast), from, to);
            check("drift step " + i + ": page found in window", match != null);
            if (match == null) {
                continue;
            }
            Reanchor.Decision decision = Reanchor.decide(
                    first, last, match, sinceBack, lastBackTarget);
            decision("drift step " + i + " (target " + targetFirst + "-" + targetLast + ")",
                    decision, expected[i]);
            if (decision.action == Reanchor.Action.SEEK_BACK) {
                sinceBack = 1_000;
                lastBackTarget = decision.targetUnit;
            }
            if (decision.corrected()) {
                first = decision.targetUnit;
                last = decision.targetLastUnit;
            }
        }

        // A second backward page immediately after a backward correction is
        // the oscillation the cooldown exists to stop.
        Reanchor.Decision again = Reanchor.decide(first, last, range(first - 4, first - 2, 1.0),
                1_000, first - 4);
        decision("repeat backward page is ignored inside the cooldown", again,
                Reanchor.Action.NONE);
    }

    // ------------------------------------------------------------------ utils

    private static void decision(String name, Reanchor.Decision actual, Reanchor.Action expected) {
        check(name + " [" + actual.reason + "]", actual.action == expected);
    }

    private static PageMatcher.Range range(int first, int last, double confidence) {
        return fakeRange(first, last, confidence);
    }

    /**
     * A range with a chosen confidence.
     *
     * <p>This harness lives in the core package so it can use the same
     * package-private constructor the matcher uses. The policy tests are about
     * unit arithmetic and confidence buckets, not about re-proving the matcher;
     * windowSearch() above covers the matching itself.
     */
    private static PageMatcher.Range fakeRange(int first, int last, double confidence) {
        return new PageMatcher.Range(first, last, 0.0, confidence < 1.0, confidence);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "ok   " : "FAIL ") + name);
    }

    private static List<String> units(int count) {
        List<String> texts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            texts.add(unitText(i));
        }
        return texts;
    }

    /** Eight unique words per unit, so a wrong placement cannot score by accident. */
    private static String unitText(int index) {
        StringBuilder text = new StringBuilder();
        for (String word : unitWords(index)) {
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(word);
        }
        return text.append('.').toString();
    }

    private static List<String> unitWords(int index) {
        return Arrays.asList(
                "u" + index + "alpha", "u" + index + "bravo", "u" + index + "charlie",
                "u" + index + "delta", "u" + index + "echo", "u" + index + "foxtrot",
                "u" + index + "golf", "u" + index + "hotel");
    }

    /** Page text covering the full units {@code from..to}. */
    private static String pageText(List<String> texts, int from, int to) {
        StringBuilder page = new StringBuilder();
        for (int i = from; i <= to; i++) {
            if (page.length() > 0) {
                page.append(' ');
            }
            page.append(texts.get(i));
        }
        return page.toString();
    }

    /**
     * Page text with two of every eight words unrelated, for a 0.75 window
     * score regardless of which leading words the fallback skips.
     */
    private static String corruptedPage(int from, int to) {
        List<String> words = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            words.addAll(unitWords(i));
        }
        StringBuilder page = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            String word = i % 8 == 0 || i % 8 == 1 ? "zzcorrupt" + i : words.get(i);
            if (page.length() > 0) {
                page.append(' ');
            }
            page.append(word);
        }
        return page.toString();
    }
}
