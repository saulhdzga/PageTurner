package dev.pageturner.core

/**
 * Splits the series link title BookOrbit publishes, e.g. `Odisea espacial #1`.
 *
 * Calibre series positions are not always integers (5.5, 8.6), so the parser
 * keeps decimals instead of truncating them and losing the ordering.
 */
object SeriesTitle {

    class Parsed(
        @JvmField val name: String,
        @JvmField val index: Double?,
    )

    private val PATTERN = Regex("""^(.*?)\s*#\s*(\d+(?:[.,]\d+)?)\s*$""")

    @JvmStatic
    fun parse(raw: String?): Parsed {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return Parsed("", null)
        }
        val match = PATTERN.matchEntire(value) ?: return Parsed(value, null)
        val name = match.groupValues[1].trim()
        val index = match.groupValues[2].replace(',', '.').toDoubleOrNull()
        if (name.isEmpty() || index == null) {
            return Parsed(value, null)
        }
        return Parsed(name, index)
    }
}
