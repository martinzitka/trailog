package io.github.martinzitka.trailog.server.support

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.absoluteValue
import kotlin.test.fail

/**
 * Detects coordinates in text that should hold none: logs, error bodies, exception messages.
 * Shared by every log-scrubbing test, storage-level now and HTTP-level later.
 *
 * A coordinate counts as leaked if it appears to three or more decimal places (about 100 m),
 * truncated or rounded, with a point or a comma as the separator, and not as part of a longer
 * number. Use distinctive coordinates in tests (say 49.1951234, 16.6078765), so a match cannot be
 * a coincidence.
 */
object CoordinateLeaks {
    /** The regex that finds [coordinate] in text, as described on [CoordinateLeaks]. */
    fun patternFor(coordinate: Double): Regex {
        val abs = BigDecimal(coordinate.absoluteValue.toString())
        val forms = listOf(RoundingMode.DOWN, RoundingMode.HALF_UP)
            .map { abs.setScale(3, it).toPlainString() }
            .distinct()
            .map { form ->
                val (whole, fraction) = form.split('.')
                "${Regex.escape(whole)}[.,]$fraction"
            }
        return Regex("(?<![0-9])(?:${forms.joinToString("|")})")
    }

    /** Every occurrence of any of [coordinates] in [text]. */
    fun find(text: String, coordinates: Collection<Double>): List<String> =
        coordinates.flatMap { c -> patternFor(c).findAll(text).map { it.value }.toList() }

    /** Fails, quoting the offending line, if any line of [lines] contains any of [coordinates]. */
    fun assertNone(lines: List<String>, coordinates: Collection<Double>) {
        val leaks = lines.filter { find(it, coordinates).isNotEmpty() }
        if (leaks.isNotEmpty()) {
            fail("${leaks.size} line(s) contain a coordinate:\n${leaks.joinToString("\n---\n")}")
        }
    }
}
