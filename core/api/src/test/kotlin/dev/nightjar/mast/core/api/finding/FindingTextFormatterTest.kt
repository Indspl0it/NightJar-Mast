package dev.nightjar.mast.core.api.finding

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.StringRef
import nightjar.contract.v1.NetType
import org.junit.Test
import java.util.Locale

class FindingTextFormatterTest {

    private val analyzerTitle = StringRef("@string/network_downgrade_title")
    private val analyzerSummary = StringRef("@string/network_downgrade_summary")
    private val reasonTitle = StringRef("@string/network_downgrade_redirect_title")
    private val reasonSummary = StringRef("@string/network_downgrade_redirect_summary")
    private val reasons = mapOf("redirect" to ReasonStrings(reasonTitle, reasonSummary))
    private val args = listOf(FindingFormatArg.Count(3), FindingFormatArg.NetworkType(NetType.NET_TYPE_GSM))

    @Test
    fun selectUsesTheReasonStringsWithTheArguments() {
        val text = FindingTextFormatter.select("redirect", args, reasons, analyzerTitle, analyzerSummary)

        assertThat(text).isEqualTo(FindingText(reasonTitle, reasonSummary, args, fromReason = true))
    }

    @Test
    fun selectFallsBackToTheAnalyzerStringsWithoutArguments() {
        val text = FindingTextFormatter.select("other_reason", args, reasons, analyzerTitle, analyzerSummary)

        assertThat(text).isEqualTo(FindingText(analyzerTitle, analyzerSummary, emptyList(), fromReason = false))
    }

    @Test
    fun selectFallsBackWhenTheDescriptorHasNoReasonStrings() {
        val text = FindingTextFormatter.select("redirect", args, emptyMap(), analyzerTitle, analyzerSummary)

        assertThat(text.fromReason).isFalse()
        assertThat(text.title).isEqualTo(analyzerTitle)
    }

    @Test
    fun formatFillsIndexedPlaceholders() {
        val text = FindingTextFormatter.formatOrNull("%1\$d moves to %2\$s.", args, Locale.ENGLISH)

        assertThat(text).isEqualTo("3 moves to GSM.")
    }

    @Test
    fun formatFillsPlainPlaceholdersInOrder() {
        assertThat(FindingTextFormatter.formatOrNull("%d moves to %s.", args, Locale.ENGLISH))
            .isEqualTo("3 moves to GSM.")
    }

    @Test
    fun formatAllowsAnArgumentTwiceAndInAnyOrder() {
        assertThat(FindingTextFormatter.formatOrNull("%2\$s, %1\$d, %2\$s", args, Locale.ENGLISH))
            .isEqualTo("GSM, 3, GSM")
    }

    @Test
    fun formatUsesTheDigitsOfTheLocale() {
        val text = FindingTextFormatter.formatOrNull(
            "%d",
            listOf(FindingFormatArg.Count(7)),
            Locale.forLanguageTag("hi-IN-u-nu-deva"),
        )

        assertThat(text).isEqualTo("७")
    }

    @Test
    fun formatKeepsTextWithoutPlaceholders() {
        assertThat(FindingTextFormatter.formatOrNull("No change.", emptyList(), Locale.ENGLISH))
            .isEqualTo("No change.")
        assertThat(FindingTextFormatter.formatOrNull("100%% sure", emptyList(), Locale.ENGLISH))
            .isEqualTo("100% sure")
        assertThat(FindingTextFormatter.formatOrNull("", emptyList(), Locale.ENGLISH)).isEmpty()
    }

    @Test
    fun formatAcceptsDecimalsAndPrecision() {
        val text = FindingTextFormatter.formatOrNull(
            "%.1f",
            listOf(FindingFormatArg.Decimal(0.25)),
            Locale.ENGLISH,
        )

        assertThat(text).isEqualTo("0.3")
    }

    @Test
    fun formatReturnsNullWhenAnArgumentIsMissing() {
        assertThat(FindingTextFormatter.formatOrNull("%1\$d and %2\$s", args.take(1), Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("%d", emptyList(), Locale.ENGLISH)).isNull()
    }

    @Test
    fun formatReturnsNullWhenAnArgumentIsNotUsed() {
        assertThat(FindingTextFormatter.formatOrNull("%1\$d", args, Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("No change.", args, Locale.ENGLISH)).isNull()
    }

    @Test
    fun formatReturnsNullForAWrongPlaceholderType() {
        // A network type is text, so %d cannot show it.
        assertThat(FindingTextFormatter.formatOrNull("%2\$d %1\$d", args, Locale.ENGLISH)).isNull()
        assertThat(
            FindingTextFormatter.formatOrNull("%f", listOf(FindingFormatArg.Count(1)), Locale.ENGLISH),
        ).isNull()
    }

    @Test
    fun formatReturnsNullForPlaceholdersItDoesNotAllow() {
        val one = listOf(FindingFormatArg.Count(1))
        assertThat(FindingTextFormatter.formatOrNull("%x", one, Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("%c", one, Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("%0\$d", one, Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("%10\$d", one, Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("100%", emptyList(), Locale.ENGLISH)).isNull()
        assertThat(FindingTextFormatter.formatOrNull("%5%", emptyList(), Locale.ENGLISH)).isNull()
    }

    @Test
    fun formatReturnsNullWhenPlainAndIndexedPlaceholdersMix() {
        assertThat(FindingTextFormatter.formatOrNull("%d %2\$s", args, Locale.ENGLISH)).isNull()
    }

    @Test
    fun formatReturnsNullForMoreThanNineArguments() {
        val ten = List(10) { FindingFormatArg.Count(it.toLong()) }
        val template = (1..10).joinToString(" ") { "%d" }
        assertThat(FindingTextFormatter.formatOrNull(template, ten, Locale.ENGLISH)).isNull()
    }

    @Test
    fun formatReturnsNullForAnInvalidFormatInsteadOfThrowing() {
        // Both flags '-' and '0' together are not valid for Java formatting.
        assertThat(
            FindingTextFormatter.formatOrNull("%-05d", listOf(FindingFormatArg.Count(1)), Locale.ENGLISH),
        ).isNull()
    }
}
