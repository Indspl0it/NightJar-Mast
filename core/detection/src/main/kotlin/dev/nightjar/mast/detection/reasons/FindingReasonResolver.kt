package dev.nightjar.mast.detection.reasons

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.finding.FindingTextFormatter
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.security.NjLog
import java.util.IllegalFormatException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Reads the text of one string resource by key. Returns null when the app has no such string. */
public fun interface ReasonStringSource {
    public fun text(key: String): String?
}

/** Where the text of a resolved reason came from. */
public enum class ReasonTextOrigin {
    /** The line of the reason, from [FindingReasonCatalog]. */
    REASON_LINE,

    /** The reason strings of the analyzer descriptor. */
    DESCRIPTOR_REASON,

    /** The summary or the title of the analyzer descriptor. */
    ANALYZER,

    /** The reason is unknown and no analyzer text fits. The text is neutral. */
    FALLBACK,
}

/**
 * The text of one finding reason.
 *
 * @property text one terse line. Never blank. Never holds the reason key.
 * @property origin where [text] came from.
 */
public data class ReasonText(public val text: String, public val origin: ReasonTextOrigin)

/**
 * Turns a finding reason key and its format arguments into one line of text.
 *
 * Timeline rows and the Incident screen use it. The order of the lookup:
 * 1. The line of the reason in [FindingReasonCatalog], formatted with the arguments. When the
 *    arguments do not fit the line, the plain line of the reason.
 * 2. The reason strings of the analyzer descriptor, when [descriptors] knows the analyzer.
 * 3. The summary of the analyzer descriptor without placeholders, then its title.
 * 4. The neutral line for an unknown reason.
 *
 * Nothing here throws on bad data. A wrong argument, a missing string or a descriptor that fails
 * to load gives the next step of the lookup. A failure of [strings] or [descriptors] is logged
 * once, never for each finding, and never carries the arguments.
 *
 * @param strings reads string resources by key. It runs on the calling thread.
 * @param descriptors finds the analyzer descriptor by analyzer ID and version, or null when it is
 *   not known. It runs on the calling thread, so give a lookup that is already in memory.
 * @param locale gives the locale to format numbers with, read at each call.
 */
public class FindingReasonResolver(
    private val strings: ReasonStringSource,
    private val descriptors: (analyzerId: String, version: Int) -> AnalyzerDescriptor? = { _, _ -> null },
    private val locale: () -> Locale = { Locale.getDefault() },
) {
    private val sourceFailureLogged = AtomicBoolean(false)

    /** Resolves the reason of [finding]. */
    public fun resolve(finding: Finding): ReasonText =
        resolve(finding.reason, finding.formatArgs, finding.analyzerId, finding.analyzerVersion)

    /**
     * Resolves [reason] with [args]. Give [analyzerId] and [analyzerVersion] to allow the analyzer
     * strings as the second and third step. A reason that came from the store has both.
     */
    public fun resolve(
        reason: String,
        args: List<FindingFormatArg> = emptyList(),
        analyzerId: String? = null,
        analyzerVersion: Int? = null,
    ): ReasonText = try {
        fromCatalog(reason, args)
            ?: fromDescriptor(reason, args, analyzerId, analyzerVersion)
            ?: fallback()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        if (sourceFailureLogged.compareAndSet(false, true)) {
            NjLog.w(TAG, "A reason text lookup failed. The neutral text is shown.", e)
        }
        ReasonText(NEUTRAL_TEXT, ReasonTextOrigin.FALLBACK)
    }

    private fun fromCatalog(reason: String, args: List<FindingFormatArg>): ReasonText? {
        val line = FindingReasonCatalog.lineOf(reason) ?: return null
        val loc = locale()
        val withArgs = line.withArgs?.let(strings::text)?.let { format(it, args, loc) }
        val text = withArgs ?: line.plain?.let(strings::text)?.let { FindingTextFormatter.formatOrNull(it, emptyList(), loc) }
        return text?.takeIf { it.isNotBlank() }?.let { ReasonText(it, ReasonTextOrigin.REASON_LINE) }
    }

    /**
     * Formats [template] with [args] like [FindingTextFormatter.formatOrNull], then puts the label
     * of each token that has a `finding_token_` string in place of the token, so a code word such
     * as `CFNRY` or `gnss` never reaches the screen when a label exists. A token without a label
     * stays as it is. Returns null when the arguments do not fit the template.
     */
    private fun format(template: String, args: List<FindingFormatArg>, loc: Locale): String? {
        val checked = FindingTextFormatter.formatOrNull(template, args, loc) ?: return null
        val labels = args.map { arg -> (arg as? FindingFormatArg.Token)?.let { tokenLabel(it.value) } }
        if (labels.all { it == null }) return checked
        val values = args.mapIndexed { i, arg -> labels[i] ?: arg.formatValue }
        return try {
            String.format(loc, template, *values.toTypedArray())
        } catch (e: IllegalFormatException) {
            checked
        }
    }

    private fun tokenLabel(token: String): String? {
        val key = TOKEN_KEY_PREFIX + token.lowercase(Locale.ROOT).replace('-', '_').replace('.', '_')
        return strings.text(key)?.takeIf { it.isNotBlank() }
    }

    private fun fromDescriptor(
        reason: String,
        args: List<FindingFormatArg>,
        analyzerId: String?,
        analyzerVersion: Int?,
    ): ReasonText? {
        if (analyzerId == null || analyzerVersion == null) return null
        val descriptor = descriptors(analyzerId, analyzerVersion) ?: return null
        val loc = locale()
        val own = descriptor.reasonStrings[reason]
        val ownText = own?.summary?.let { strings.text(it.key) }?.let { format(it, args, loc) }
        if (!ownText.isNullOrBlank()) return ReasonText(ownText, ReasonTextOrigin.DESCRIPTOR_REASON)
        val summary = strings.text(descriptor.strings.summary.key)
            ?.let { FindingTextFormatter.formatOrNull(it, emptyList(), loc) }
        if (!summary.isNullOrBlank()) return ReasonText(summary, ReasonTextOrigin.ANALYZER)
        val title = strings.text(descriptor.strings.title.key)?.takeIf { it.isNotBlank() }
        return title?.let { ReasonText(it, ReasonTextOrigin.ANALYZER) }
    }

    private fun fallback(): ReasonText {
        val text = strings.text(FindingReasonCatalog.UNKNOWN_KEY)?.takeIf { it.isNotBlank() } ?: NEUTRAL_TEXT
        return ReasonText(text, ReasonTextOrigin.FALLBACK)
    }

    public companion object {
        /** The text when even the neutral string is missing. Keep it the same as the string. */
        public const val NEUTRAL_TEXT: String = "Event on this cell"

        /** The start of the string key of a token label: `finding_token_` and the token in lower case. */
        public const val TOKEN_KEY_PREFIX: String = "finding_token_"

        private const val TAG: String = "FindingReasonResolver"
    }
}
