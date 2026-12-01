package dev.nightjar.mast.ui.design.component.sheet

import dev.nightjar.mast.ui.design.R

/*
 * Models and pure rules of the sheet layouts. They hold no Compose state, so plain unit tests check
 * them without a device.
 */

/** Items trimmed, without blanks and without repeats (ignoring case). */
internal fun cleanItems(items: List<String>): List<String> {
    val out = mutableListOf<String>()
    items.forEach { item ->
        val clean = item.trim()
        if (clean.isNotEmpty() && out.none { it.equals(clean, ignoreCase = true) }) out += clean
    }
    return out
}

/** Why the lockdown button is disabled. */
internal sealed interface LockdownHold {
    /** The sheet offers durations and none is selected. */
    data object NoDuration : LockdownHold
}

/**
 * Why the lockdown button is disabled, or null when it is enabled. With no durations on offer, no
 * selection is needed.
 */
internal fun lockdownHold(durationCount: Int, selectedDuration: Int): LockdownHold? =
    if (durationCount > 0 && selectedDuration !in 0 until durationCount) LockdownHold.NoDuration else null

/** The three export formats of the share sheet. */
enum class ExportFormat(internal val icon: String, internal val nameRes: Int, internal val extensionRes: Int) {
    /** A short PDF report. */
    Summary("picture_as_pdf", R.string.design_protect_export_summary, R.string.design_protect_export_summary_ext),

    /** The raw events as a capture file. */
    EvidencePack("lan", R.string.design_protect_export_evidence, R.string.design_protect_export_evidence_ext),

    /** The full text log. */
    FullLog("receipt_long", R.string.design_protect_export_full_log, R.string.design_protect_export_full_log_ext),
}
