package dev.pageturner.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Plain {@code javac} harness for the initial resume decision.
 *
 * <p>Covers the rule that fixes the real defect: the saved percentage is a
 * position in the text, the alignment is indexed by time, and on a real book
 * those diverge by hundreds of units. The visible page text must win when it
 * can be found; the percentage is only the fallback, and it is labelled
 * approximate.
 *
 * <p>Run through {@code tools/test-core.sh}. No JUnit by design.
 */
public final class ResumeLocatorCheck {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        exactPageFarFromPercentage();
        fallsBackWhenNoMatch();
        fallsBackWhenKindleUnreachable();
        fallsBackWhenTextEmpty();
        fallsBackWhenBookDiffers();
        fallsBackBelowConfidenceFloor();
        textBeatsAPlainPercentage();
        highestConfidenceWins();
        labels();
        report();
    }

    // ------------------------------------------------------------- the fix

    private static void exactPageFarFromPercentage() {
        // Twenty units; the page is unit 15's text, while 5% maps near unit 1.
        // This is the device defect in miniature: the text and the percentage
        // disagree, and the text must win.
        PageMatcher matcher = matcher(20);
        ResumeLocator.Placement placed = ResumeLocator.place(
                matcher, unitText(15), true, true, 343, 1, 5);

        check("exact page wins over a far-away percentage",
                placed.start.located() && placed.start.unit == 15);
        check("exact page carries the page match for page turns",
                placed.pageMatch != null && placed.pageMatch.firstUnit == 15);
        check("exact page reports its full confidence",
                placed.start.confidence == 1.0);
        check("exact page keeps the saved percentage for the log",
                placed.start.percent == 5);
    }

    private static void fallsBackWhenNoMatch() {
        PageMatcher matcher = matcher(20);
        ResumeLocator.Placement placed = ResumeLocator.place(
                matcher, "palabras que no aparecen en este audiolibro en absoluto",
                true, true, 343, 4, 41);

        check("no page match falls back to the percentage",
                placed.start.source == ResumeLocator.Source.PERCENT
                        && placed.start.unit == 4);
        check("no page match is labelled approximate", placed.start.approximate());
        check("no page match keeps the match absent", placed.pageMatch == null);
    }

    private static void fallsBackWhenKindleUnreachable() {
        PageMatcher matcher = matcher(20);
        ResumeLocator.Placement placed = ResumeLocator.place(
                matcher, unitText(15), false, true, 0, 4, 41);

        check("unreachable Kindle falls back to the percentage",
                placed.start.source == ResumeLocator.Source.PERCENT
                        && placed.start.unit == 4);
        check("unreachable Kindle does not trust a stray page match",
                !placed.start.located());
    }

    private static void fallsBackWhenTextEmpty() {
        PageMatcher matcher = matcher(20);
        for (String empty : Arrays.asList("", "   ", null)) {
            ResumeLocator.Placement placed = ResumeLocator.place(
                    matcher, empty, true, true, 343, 4, 41);
            check("empty text falls back to the percentage (" + quote(empty) + ")",
                    placed.start.source == ResumeLocator.Source.PERCENT
                            && placed.start.unit == 4);
        }
    }

    private static void fallsBackWhenBookDiffers() {
        PageMatcher matcher = matcher(20);
        ResumeLocator.Placement placed = ResumeLocator.place(
                matcher, unitText(15), true, false, 343, 4, 41);

        check("different book falls back to the percentage",
                placed.start.source == ResumeLocator.Source.PERCENT
                        && placed.start.unit == 4);
        check("different book still keeps the page range for page turns",
                placed.pageMatch != null && placed.pageMatch.firstUnit == 15);
    }

    private static void fallsBackBelowConfidenceFloor() {
        // PageMatcher only returns approximate matches at 0.65 or better, so a
        // score just under the 0.70 floor has to be built directly.
        PageMatcher.Range weak = new PageMatcher.Range(7, 7, 0.0, true, 0.68);
        ResumeLocator.Start start = ResumeLocator.decide(
                weak, true, true, 343, 4, 41);
        check("a match below the confidence floor falls back",
                start.source == ResumeLocator.Source.PERCENT && start.unit == 4);
        check("a rejected match still reports its confidence",
                start.confidence == 0.68);

        PageMatcher.Range strong = new PageMatcher.Range(7, 7, 0.0, true, 0.70);
        ResumeLocator.Start accepted = ResumeLocator.decide(
                strong, true, true, 343, 4, 41);
        check("a match at the floor is accepted",
                accepted.source == ResumeLocator.Source.PAGE && accepted.unit == 7);
    }

    private static void textBeatsAPlainPercentage() {
        // The same page, once with the text available and once without: the
        // located start and the approximate fallback must differ clearly.
        PageMatcher matcher = matcher(20);
        ResumeLocator.Start located = ResumeLocator.place(
                matcher, unitText(15), true, true, 343, 2, 10).start;
        ResumeLocator.Start approximate = ResumeLocator.place(
                matcher, "", true, true, 343, 2, 10).start;

        check("located start is not the percentage unit", located.unit != approximate.unit);
        check("fallback label names the percentage",
                approximate.label().equals("Continue from 10% (approximate)"));
    }

    private static void highestConfidenceWins() {
        // Two candidate passages share the page's opening words. The first
        // (earlier) one misreads a word; the second matches all eight. The
        // approximate search must report the stronger candidate, not the first.
        List<String> texts = new ArrayList<>();
        texts.add("relleno inicial que no coincide con la pagina visible");
        texts.add("uno dos tres cuatro cinco seis siete sietexxxx cierre");
        texts.add("relleno intermedio para separar los dos candidatos");
        texts.add("uno, dos, tres, cuatro, cinco, seis, siete, ocho y algo mas");
        texts.add("relleno final que tampoco coincide con la pagina visible");
        PageMatcher matcher = PageMatcher.of(texts);

        String page = "uno dos tres cuatro cinco seis siete ocho nueve diez";
        ResumeLocator.Placement placed = ResumeLocator.place(
                matcher, page, true, true, 343, 0, 41);

        check("the strongest partial candidate wins",
                placed.start.located() && placed.start.unit == 3);
        check("the strongest candidate matches all eight words",
                placed.start.confidence == 1.0);
    }

    // ---------------------------------------------------------------- labels

    private static void labels() {
        PageMatcher matcher = matcher(20);
        ResumeLocator.Start page = ResumeLocator.place(
                matcher, unitText(15), true, true, 343, 2, 41).start;
        check("located label names the page",
                page.label().equals("Continue from page 343"));
        check("located status names the page",
                page.status().contains("Kindle page 343"));

        ResumeLocator.Start percent = ResumeLocator.place(
                matcher, "", true, true, 343, 2, 41).start;
        check("approximate label names the percentage",
                percent.label().equals("Continue from 41% (approximate)"));
        check("approximate status says approximate",
                percent.status().contains("41% (approximate)"));

        ResumeLocator.Start none = ResumeLocator.decide(null, true, true, 343, 0, 0);
        check("no saved progress is just Play", none.label().equals("Play"));
        check("no saved progress is not resumable", !none.resumable());
        check("located resume is resumable", page.resumable());
    }

    // --------------------------------------------------------------- helpers

    private static PageMatcher matcher(int units) {
        List<String> texts = new ArrayList<>(units);
        for (int i = 0; i < units; i++) {
            texts.add(unitText(i));
        }
        return PageMatcher.of(texts);
    }

    /** Long enough for PageMatcher's exact probes, unique enough to be exact. */
    private static String unitText(int i) {
        return "unidad " + i + " con suficiente texto propio para que la busqueda "
                + "exacta la encuentre sin confundirla con las demas unidades "
                + "numeradas de este libro de prueba";
    }

    private static String quote(String text) {
        return text == null ? "null" : "\"" + text + "\"";
    }

    private static void check(String label, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("ok   " + label);
        } else {
            failures++;
            System.out.println("FAIL " + label);
        }
    }

    private static void report() {
        System.out.println();
        System.out.println(failures == 0
                ? "PASS " + checks + " checks"
                : "FAIL " + failures + " of " + checks + " checks");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
