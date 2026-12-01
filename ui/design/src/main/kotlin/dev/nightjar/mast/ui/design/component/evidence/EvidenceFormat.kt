package dev.nightjar.mast.ui.design.component.evidence

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.NumberFormat
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale

/**
 * Formats the time and size of evidence rows for one locale, time zone and 12-hour or 24-hour
 * setting. Times show seconds and milliseconds, because the order of modem messages matters.
 *
 * Use it only on the main thread: the number format inside is not thread-safe.
 */
@Stable
class EvidenceFormat(locale: Locale, zone: ZoneId, is24Hour: Boolean) {
    private val clock: DateTimeFormatter = DateTimeFormatter
        .ofPattern(clockPatternWithMillis(DateFormat.getBestDateTimePattern(locale, clockSkeleton(is24Hour))), locale)
        .withDecimalStyle(DecimalStyle.of(locale))
        .withZone(zone)
    private val numbers: NumberFormat = NumberFormat.getIntegerInstance(locale)

    /**
     * The clock time of [atMillis], or null when it is absent, not positive or out of range.
     * Out of range means after the end of year 9999 UTC: java.time can format such an instant,
     * but it is a corrupt value, and a clock time for it would look like real evidence.
     */
    fun time(atMillis: Long?): String? {
        if (atMillis == null || atMillis <= 0L || atMillis > MAX_EPOCH_MILLIS) return null
        return try {
            clock.format(Instant.ofEpochMilli(atMillis))
        } catch (_: DateTimeException) {
            null
        }
    }

    /** The localized number of [bytes], or null when it is absent or negative. */
    fun bytes(bytes: Int?): String? = if (bytes == null || bytes < 0) null else numbers.format(bytes.toLong())
}

/** 9999-12-31T23:59:59.999Z, the last instant that [EvidenceFormat.time] shows. */
private const val MAX_EPOCH_MILLIS: Long = 253_402_300_799_999L

/** The clock skeleton with seconds: `Hms` for the 24-hour clock, `hms` for the 12-hour clock. */
private fun clockSkeleton(is24Hour: Boolean): String = if (is24Hour) "Hms" else "hms"

/**
 * Adds milliseconds after the seconds field of a localized clock [pattern]: `HH:mm:ss` gives
 * `HH:mm:ss.SSS` and `h:mm:ss a` gives `h:mm:ss.SSS a`. Quoted text stays as it is. A pattern
 * without a seconds field comes back unchanged.
 */
internal fun clockPatternWithMillis(pattern: String): String {
    var quoted = false
    var secondsEnd = -1
    var i = 0
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\'') {
            quoted = !quoted
        } else if (!quoted && c == 's') {
            var end = i
            while (end + 1 < pattern.length && pattern[end + 1] == 's') end++
            secondsEnd = end
            i = end
        }
        i++
    }
    if (secondsEnd < 0) return pattern
    return pattern.substring(0, secondsEnd + 1) + ".SSS" + pattern.substring(secondsEnd + 1)
}

/**
 * [EvidenceFormat] for the current locale, the 12-hour or 24-hour setting and [zone]. A change of
 * any of them gives a new instance.
 */
@Composable
fun rememberEvidenceFormat(zone: ZoneId = ZoneId.systemDefault()): EvidenceFormat {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(context)
    // Locale.ROOT only for an empty locale list, which Android does not give.
    val locale = if (configuration.locales.isEmpty) Locale.ROOT else configuration.locales[0]
    return remember(locale, zone, is24Hour) { EvidenceFormat(locale, zone, is24Hour) }
}
