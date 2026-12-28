package dev.pageturner.core;

/**
 * Plain javac harness for BookOrbit/Calibre series title parsing.
 *
 * <p>Series positions in this library include decimals (5.5, 8.6). The old
 * integer-only parse lost them and reordered series blocks.
 */
public final class SeriesTitleCheck {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        integerIndex();
        decimalIndex();
        commaDecimal();
        standalone();
        empty();
        System.out.println();
        System.out.println(failures == 0
                ? "PASS " + checks + " checks"
                : "FAIL " + failures + " of " + checks + " checks");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static void integerIndex() {
        SeriesTitle.Parsed parsed = SeriesTitle.parse("Odisea espacial #1");
        check("integer: name", "Odisea espacial".equals(parsed.name));
        check("integer: index", Double.valueOf(1.0).equals(parsed.index));
    }

    private static void decimalIndex() {
        SeriesTitle.Parsed parsed = SeriesTitle.parse("Dune #5.5");
        check("decimal: name", "Dune".equals(parsed.name));
        check("decimal: index", Double.valueOf(5.5).equals(parsed.index));
    }

    private static void commaDecimal() {
        SeriesTitle.Parsed parsed = SeriesTitle.parse("Saga #8,6");
        check("comma decimal: name", "Saga".equals(parsed.name));
        check("comma decimal: index", Double.valueOf(8.6).equals(parsed.index));
    }

    private static void standalone() {
        SeriesTitle.Parsed parsed = SeriesTitle.parse("  Un libro solo  ");
        check("standalone: name", "Un libro solo".equals(parsed.name));
        check("standalone: no index", parsed.index == null);
    }

    private static void empty() {
        SeriesTitle.Parsed parsed = SeriesTitle.parse(null);
        check("empty: name", "".equals(parsed.name));
        check("empty: no index", parsed.index == null);
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("PASS " + label);
        } else {
            System.out.println("FAIL " + label);
            failures++;
        }
    }
}
