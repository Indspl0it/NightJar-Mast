package dev.nightjar.mast.research.livelog.data

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * The console filter. Every part that is set must match.
 *
 * @property sources The sources to show. Empty shows none.
 * @property sim The SIM slot to show, or null for all. -1 is the whole device.
 * @property text Text that the line must hold, ignoring case. Blank matches all.
 * @property code A log code or SSID that the line must have. Null matches all.
 * @property regex A regular expression that must find a match in the line. Blank matches all.
 */
data class ConsoleFilter(
    val sources: Set<ConsoleSource> = ConsoleSource.entries.toSet(),
    val sim: Int? = null,
    val text: String = "",
    val code: Int? = null,
    val regex: String = "",
)

/** Why the regular expression is not used. */
enum class RegexProblem {
    /** The text is not a valid regular expression. */
    INVALID,

    /** One line took more than the time budget. */
    TOO_SLOW,
}

/**
 * Compiles a [ConsoleFilter] and tests lines against it.
 *
 * The regular expression has a budget of [budgetNs] per line. A line that takes longer stops the
 * test, and the regex part switches off for this filter with [RegexProblem.TOO_SLOW]: the other
 * parts still apply. [clockNs] is the clock for the budget.
 */
class CompiledFilter(
    val filter: ConsoleFilter,
    private val budgetNs: Long = DEFAULT_BUDGET_NS,
    private val clockNs: () -> Long = System::nanoTime,
) {
    private val pattern: Pattern?

    /** Why the regex part is off, or null when it is on or not set. */
    var regexProblem: RegexProblem? = null
        private set

    init {
        pattern = if (filter.regex.isBlank()) {
            null
        } else {
            try {
                Pattern.compile(filter.regex)
            } catch (_: PatternSyntaxException) {
                regexProblem = RegexProblem.INVALID
                null
            }
        }
    }

    fun matches(line: ConsoleLine): Boolean {
        if (line.source !in filter.sources) return false
        if (filter.sim != null && line.sim != filter.sim) return false
        if (filter.code != null && line.logCode != filter.code && line.ssid != filter.code) return false
        if (filter.text.isNotBlank() && !line.text.contains(filter.text, ignoreCase = true)) return false
        val regex = pattern ?: return true
        if (regexProblem != null) return true
        val deadline = clockNs() + budgetNs
        return try {
            regex.matcher(DeadlineCharSequence(line.text, deadline, clockNs)).find()
        } catch (_: RegexTimeout) {
            regexProblem = RegexProblem.TOO_SLOW
            true
        } catch (_: StackOverflowError) {
            regexProblem = RegexProblem.TOO_SLOW
            true
        }
    }

    companion object {
        /** 10 ms per line. */
        const val DEFAULT_BUDGET_NS: Long = 10_000_000
    }
}

private class RegexTimeout : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Text that stops a regular expression when its deadline passes. The matcher reads characters
 * through [get], so even a pattern with heavy backtracking stops in time.
 */
private class DeadlineCharSequence(
    private val text: CharSequence,
    private val deadlineNs: Long,
    private val clockNs: () -> Long,
) : CharSequence {
    private var reads = 0

    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        reads++
        if (reads and CHECK_MASK == 0 && clockNs() > deadlineNs) throw RegexTimeout()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        DeadlineCharSequence(text.subSequence(startIndex, endIndex), deadlineNs, clockNs)

    override fun toString(): String = text.toString()

    private companion object {
        /** Reads the clock once every 64 characters. */
        const val CHECK_MASK = 63
    }
}
