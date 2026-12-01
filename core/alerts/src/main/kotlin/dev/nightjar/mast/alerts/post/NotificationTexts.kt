package dev.nightjar.mast.alerts.post

import android.content.Context
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The words that every incident notification shares, so that the alert, the quiet notifier and the
 * digest say the same thing the same way.
 *
 * - Title: the verdict word, then the finding: "Threat · Encryption off".
 * - Text: "SIM 1 · Cell 50117 · 14:01".
 * - Time: 24-hour, in the time zone of the phone.
 */
internal object NotificationTexts {
    /** Joins the parts of a title or a text. */
    const val SEPARATOR: String = " · "

    // 24-hour time of day. The zone is set at the use.
    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    /** "Threat", "Suspicious" or "Info". */
    fun verdictWord(context: Context, verdict: Verdict): String = context.getString(
        when (verdict) {
            Verdict.LIKELY_ATTACK -> R.string.alert_post_verdict_likely
            Verdict.WORTH_A_LOOK -> R.string.alert_post_verdict_worth
            Verdict.INFO -> R.string.alert_post_verdict_info
        },
    )

    /** "Threat · Encryption off": the verdict word and [second]. */
    fun title(context: Context, first: String, second: String): String =
        context.getString(R.string.alert_post_title, first, second)

    /** "14:01": the time of [epochMs] in 24-hour form. */
    fun clock(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        CLOCK.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** "SIM 1", "Both SIMs" or "This phone" for [sims]. */
    fun simLabel(context: Context, sims: Set<SimSlot>): String {
        val real = sims.filterNot { it.isDevice }
        return when {
            real.isEmpty() -> context.getString(R.string.alert_sim_device)
            real.size == 1 -> context.getString(R.string.alert_sim_one, (real.single().index + 1).toString())
            else -> context.getString(R.string.alert_sim_both)
        }
    }
}
