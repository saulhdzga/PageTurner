package dev.pageturner.app;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Best-effort detection of an audiobook generated from a different edition than
 * the book open on the Kindle.
 *
 * <p>The plugin's {@code status} reply carries only the book's path, not its
 * metadata. The title therefore comes from the file name, and the language is
 * inferred from the page text. Both checks are deliberately conservative: a
 * warning is produced only when the evidence is clear, and it never blocks
 * playback. A false positive costs one line of text; a false negative costs the
 * reader a confusing first page.
 */
final class EditionWarning {

    static final String MESSAGE =
            "This audiobook was generated from a different edition \u2014 pages may not line up.";

    /** Words that are common in English prose and rare in Spanish, and vice versa. */
    private static final Set<String> ENGLISH = new HashSet<>(Arrays.asList(
            "the", "and", "of", "to", "in", "that", "was", "his", "her", "it", "is",
            "he", "she", "you", "for", "on", "with", "as", "at", "but", "by", "not",
            "this", "be", "from", "had", "they", "which", "have", "were", "been",
            "their", "there", "what", "when", "who", "will", "would", "could",
            "should", "said"));

    private static final Set<String> SPANISH = new HashSet<>(Arrays.asList(
            "el", "la", "los", "las", "de", "que", "y", "en", "un", "una", "del",
            "al", "se", "por", "con", "su", "sus", "para", "como", "pero", "le",
            "ya", "este", "esta", "entre", "cuando", "muy", "sin", "sobre",
            "tambien", "me", "hasta", "hay", "donde", "quien", "desde", "todo",
            "nos", "durante", "todos", "uno", "les", "ni", "contra", "otros",
            "ese", "eso", "ante", "ellos", "esto", "antes", "algunos", "unos",
            "yo", "otro", "otras", "otra", "tanto", "esa", "estos", "mucho",
            "quienes", "nada", "muchos", "cual", "poco", "ella", "estar", "estas",
            "algunas", "algo", "nosotros", "mi", "mis", "tu", "tus", "ellas", "os",
            "mio", "mia", "tuyo", "tuya", "suyo", "suya", "nuestro", "nuestra"));

    /** Short words that appear in titles without identifying the work. */
    private static final Set<String> TITLE_STOP = new HashSet<>(Arrays.asList(
            "the", "and", "of", "for", "with", "los", "las", "el", "la", "de",
            "del", "y", "en", "un", "una", "von", "van", "der", "die", "das"));

    private EditionWarning() {
    }

    /**
     * @return the warning to show once, or {@code null} when the sources look
     *         like the same edition
     */
    static String check(AudiobookAlignment alignment, String kindleBookPath, String pageText) {
        if (alignment == null) {
            return null;
        }
        return languageDiffers(alignment.language, pageText)
                || titleDiffers(alignment.title, kindleBookPath) ? MESSAGE : null;
    }

    private static boolean languageDiffers(String declared, String pageText) {
        String primary = primaryLanguage(declared);
        if (primary.isEmpty()) {
            return false;
        }
        String detected = detectLanguage(pageText);
        return !detected.isEmpty() && !detected.equals(primary);
    }

    /** {@code es-MX} and {@code es_MX} both yield {@code es}. */
    private static String primaryLanguage(String language) {
        if (language == null) {
            return "";
        }
        String lower = stripAccents(language.trim().toLowerCase(Locale.ROOT));
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '-' || c == '_') {
                return lower.substring(0, i);
            }
        }
        return lower;
    }

    /**
     * Only English and Spanish are classified, because those are the two
     * editions the library actually holds. A page without enough prose (an
     * image page, a chapter heading) yields no opinion.
     */
    private static String detectLanguage(String text) {
        if (text == null) {
            return "";
        }
        int english = 0;
        int spanish = 0;
        int words = 0;
        StringBuilder token = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i == text.length() ? ' ' : text.charAt(i);
            if (Character.isLetter(c)) {
                token.append(Character.toLowerCase(c));
                continue;
            }
            if (token.length() == 0) {
                continue;
            }
            String word = stripAccents(token.toString());
            token.setLength(0);
            words++;
            if (ENGLISH.contains(word)) {
                english++;
            } else if (SPANISH.contains(word)) {
                spanish++;
            }
        }
        if (words < 30) {
            return "";
        }
        if (english >= 5 && english * 2 > spanish * 3) {
            return "en";
        }
        if (spanish >= 5 && spanish * 2 > english * 3) {
            return "es";
        }
        return "";
    }

    /**
     * A file name is usually {@code Author - Title.epub}, so the alignment's
     * title is compared by significant words rather than equality: every title
     * word appearing somewhere in the file name counts as the same work.
     *
     * <p>Package-visible so the resume decision can use the same title test as
     * the warning instead of inventing a second one.
     */
    static boolean titleDiffers(String alignmentTitle, String kindleBookPath) {
        Set<String> expected = titleWords(alignmentTitle);
        if (expected.isEmpty()) {
            return false;
        }
        Set<String> actual = titleWords(baseName(kindleBookPath));
        if (actual.isEmpty()) {
            return false;
        }
        for (String word : expected) {
            if (actual.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> titleWords(String text) {
        Set<String> words = new HashSet<>();
        if (text == null) {
            return words;
        }
        String normalized = stripAccents(text.toLowerCase(Locale.ROOT));
        StringBuilder token = new StringBuilder();
        for (int i = 0; i <= normalized.length(); i++) {
            char c = i == normalized.length() ? ' ' : normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                token.append(c);
                continue;
            }
            if (token.length() >= 3) {
                String word = token.toString();
                if (!TITLE_STOP.contains(word)) {
                    words.add(word);
                }
            }
            token.setLength(0);
        }
        return words;
    }

    private static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String name = path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** Removes diacritics so {@code Suárez} and {@code Suarez} compare equal. */
    private static String stripAccents(String text) {
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
