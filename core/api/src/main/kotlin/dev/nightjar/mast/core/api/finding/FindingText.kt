package dev.nightjar.mast.core.api.finding

import dev.nightjar.mast.core.api.feature.StringRef
import kotlinx.serialization.Serializable
import java.util.IllegalFormatException
import java.util.Locale

/**
 * The title and summary string of one analyzer reason, as the analyzer descriptor names them.
 *
 * @property title the short name of a finding with this reason.
 * @property summary the sentences that tell the user what a finding with this reason means.
 * In an analyzer descriptor these are the `strings` of a signals entry, with the YAML keys
 * `title` and `summary`.
 *
 * @since apiLevel 1
 */
@Serializable
public data class ReasonStrings(
    public val title: StringRef,
    public val summary: StringRef,
)

/**
 * The strings to show for one finding, and the arguments to format them with.
 *
 * @property title the title string.
 * @property summary the summary string.
 * @property args the format arguments, in placeholder order. Empty when [fromReason] is false.
 * @property fromReason true when the strings are the reason strings of the finding. False when
 *   the reason has no strings and the analyzer strings are used instead.
 * @since apiLevel 1
 */
public data class FindingText(
    public val title: StringRef,
    public val summary: StringRef,
    public val args: List<FindingFormatArg>,
    public val fromReason: Boolean,
)

/**
 * Selects and formats the strings of a finding.
 *
 * The user interface uses it like this:
 * 1. [select] gives the strings and arguments.
 * 2. The UI reads the text of each string resource for the current locale.
 * 3. [formatOrNull] formats that text. When it returns null, the UI shows the text of the
 *    analyzer title and summary without arguments.
 *
 * Nothing here throws on bad data, so a wrong descriptor or a wrong producer never stops a screen.
 *
 * @since apiLevel 1
 */
public object FindingTextFormatter {
    /**
     * Returns the strings for a finding with [reason] and [args].
     *
     * The reason strings in [reasonStrings] win when they have an entry for [reason]. Otherwise
     * the analyzer strings [analyzerTitle] and [analyzerSummary] are used, without arguments,
     * because the analyzer strings do not know the placeholders of a reason.
     */
    public fun select(
        reason: String,
        args: List<FindingFormatArg>,
        reasonStrings: Map<String, ReasonStrings>,
        analyzerTitle: StringRef,
        analyzerSummary: StringRef,
    ): FindingText {
        val strings = reasonStrings[reason]
        return if (strings == null) {
            FindingText(analyzerTitle, analyzerSummary, emptyList(), fromReason = false)
        } else {
            FindingText(strings.title, strings.summary, args, fromReason = true)
        }
    }

    /**
     * Formats [template] with [args] for [locale]. Returns null when the template does not match
     * the arguments: a placeholder with no argument, an argument with no placeholder, a
     * placeholder of the wrong type, or a template that is not a valid format.
     *
     * A template without placeholders and with no arguments comes back unchanged, except that
     * `%%` becomes `%` and `%n` becomes a line break, as in any format call.
     */
    public fun formatOrNull(template: String, args: List<FindingFormatArg>, locale: Locale): String? {
        if (FindingFormatArg.checkList(args) != null) return null
        val placeholders = placeholdersOf(template) ?: return null
        val used = placeholders.map { it.index }.toSet()
        if (used != args.indices.map { it + 1 }.toSet()) return null
        for (placeholder in placeholders) {
            val arg = args.getOrNull(placeholder.index - 1) ?: return null
            if (!placeholder.accepts(arg)) return null
        }
        return try {
            String.format(locale, template, *args.map { it.formatValue }.toTypedArray())
        } catch (e: IllegalFormatException) {
            null
        }
    }

    private class Placeholder(val index: Int, val conversion: Char) {
        fun accepts(arg: FindingFormatArg): Boolean = when (conversion.lowercaseChar()) {
            's' -> true
            'd' -> arg.formatValue is Long
            'f', 'e', 'g' -> arg.formatValue is Double
            else -> false
        }
    }

    /**
     * Returns the placeholders of [template], or null when the template has a placeholder that
     * this formatter does not allow. Allowed: `%s`, `%d`, `%f`, `%e`, `%g` (also upper case), with
     * an optional `n$` index, flags, width and precision, plus `%%` and `%n`. A template mixes
     * either only indexed or only plain placeholders. Plain placeholders take the arguments in
     * order.
     */
    private fun placeholdersOf(template: String): List<Placeholder>? {
        val result = mutableListOf<Placeholder>()
        var plainCount = 0
        var indexedCount = 0
        var position = 0
        while (position < template.length) {
            val percent = template.indexOf('%', position)
            if (percent < 0) break
            val match = PLACEHOLDER.find(template, percent)
            if (match == null || match.range.first != percent) return null
            val conversion = match.groupValues[CONVERSION_GROUP].single()
            position = match.range.last + 1
            if (conversion == '%' || conversion == 'n') {
                if (match.value.length != 2) return null
                continue
            }
            val explicit = match.groupValues[INDEX_GROUP]
            val index = if (explicit.isEmpty()) {
                plainCount++
                plainCount
            } else {
                indexedCount++
                explicit.toIntOrNull() ?: return null
            }
            if (index < 1 || index > FindingFormatArg.MAX_ARGS) return null
            result += Placeholder(index, conversion)
        }
        if (plainCount > 0 && indexedCount > 0) return null
        return result
    }

    private const val INDEX_GROUP = 1
    private const val CONVERSION_GROUP = 2
    private val PLACEHOLDER = Regex("%(?:([1-9][0-9]?)\\$)?[-#+ 0,(]*[0-9]*(?:\\.[0-9]+)?([sSdfeEgG%n])")
}
