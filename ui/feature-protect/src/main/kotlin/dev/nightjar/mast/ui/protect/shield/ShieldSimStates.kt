package dev.nightjar.mast.ui.protect.shield

import android.content.Context
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.ui.design.component.sheet.ShieldSimState
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.failureText

/**
 * The per-SIM part of the setting sheet, from the live journal rows of one feature.
 *
 * @property rows One row for each SIM, in SIM order, with the state word: Applied, After modem restart, Waiting,
 *   Paused or Failed. A row for the whole phone gives the same state to every SIM in the phone.
 * @property restartLine "SIM 2 applies after a modem restart." when a change waits for a modem restart, else null.
 */
internal data class ShieldSimStates(val rows: List<ShieldSimState>, val restartLine: String?)

/**
 * The per-SIM states of [rows]. A row for the whole phone (no SIM) counts for each of [simNumbers], or for
 * "All SIMs" when the phone lists none. A SIM with several rows shows the newest state, which is the last row.
 */
internal fun simStatesOf(
    context: Context,
    rows: List<AppliedRow>,
    simNumbers: List<Int>,
    carriers: Map<Int, String> = emptyMap(),
): ShieldSimStates {
    val bySim = LinkedHashMap<Int?, AppliedRow>()
    for (row in rows.sortedBy { it.sinceMs }) {
        if (row.sim == null) {
            if (simNumbers.isEmpty()) bySim[null] = row else simNumbers.forEach { bySim[it - 1] = row }
        } else {
            bySim[row.sim?.index] = row
        }
    }
    val ordered = bySim.entries.sortedBy { it.key ?: -1 }
    val states = ordered.map { (sim, row) ->
        val title = sim?.let { carrierTitle(context, it, carriers) } ?: context.getString(R.string.protect_all_sims)
        val (word, detail, pending) = when (row.state) {
            AppliedState.APPLIED -> Triple(context.getString(R.string.shield_sim_applied), null, false)
            AppliedState.HELD -> if (row.heldReason == HeldReason.NEEDS_MODEM_RESTART) {
                Triple(context.getString(R.string.shield_sim_after_restart), null, true)
            } else {
                Triple(context.getString(R.string.shield_sim_waiting), context.getString(heldRes(row.heldReason)).replaceFirstChar { it.uppercase() }, true)
            }
            AppliedState.PAUSED -> Triple(context.getString(R.string.shield_sim_paused), null, true)
            AppliedState.FAILED -> Triple(
                context.getString(R.string.shield_sim_failed),
                failureText(context, row.failureReason).replaceFirstChar { it.uppercase() },
                false,
            )
        }
        ShieldSimState(title = title, value = word, detail = detail, pending = pending)
    }
    val waiting = ordered.filter { it.value.state == AppliedState.HELD && it.value.heldReason == HeldReason.NEEDS_MODEM_RESTART }
        .map { (sim, _) -> sim?.let { context.getString(R.string.protect_sim_label, it + 1) } ?: context.getString(R.string.protect_all_sims) }
    val line = when (waiting.size) {
        0 -> null
        1 -> context.getString(if (ordered.size == 1 && ordered.first().key == null) R.string.shield_restart_line_many else R.string.shield_restart_line_one, waiting.first())
        else -> context.getString(
            R.string.shield_restart_line_many,
            context.getString(R.string.shield_applied_and, waiting.dropLast(1).joinToString(", "), waiting.last()),
        )
    }
    return ShieldSimStates(states, line)
}

/**
 * The row title of SIM [slot]: its carrier name, or "SIM n" when the name is not known. When another SIM has the
 * same carrier name, "SIM n" follows the name so that the rows stay apart.
 */
private fun carrierTitle(context: Context, slot: Int, carriers: Map<Int, String>): String {
    val label = context.getString(R.string.protect_sim_label, slot + 1)
    val name = carriers[slot]?.takeIf { it.isNotBlank() } ?: return label
    val shared = carriers.count { (other, otherName) -> other != slot && otherName == name } > 0
    return if (shared) context.getString(R.string.shield_sim_carrier_shared, name, slot + 1) else name
}

private fun heldRes(reason: HeldReason?): Int = when (reason) {
    HeldReason.CALL_ACTIVE -> R.string.shield_held_call
    HeldReason.WAITING_FOR_HOOK -> R.string.shield_held_hook
    HeldReason.NEEDS_MODEM_RESTART -> R.string.shield_held_restart
    null -> R.string.shield_held_unknown
}

/**
 * "Level default: On at Prevent and Lockdown, Off at Detect." from what each level sets. Null when no level has a
 * value. [names] gives the name of a level.
 */
internal fun levelDefaultLineOf(context: Context, defaults: List<Pair<Level, Boolean>>, names: (Level) -> String): String? {
    if (defaults.isEmpty()) return null
    fun part(on: Boolean): String? {
        val levels = defaults.filter { it.second == on }.map { names(it.first) }
        if (levels.isEmpty()) return null
        val list = if (levels.size == 1) levels.first() else context.getString(R.string.shield_applied_and, levels.dropLast(1).joinToString(", "), levels.last())
        return context.getString(R.string.shield_level_default_part, context.getString(if (on) R.string.protect_value_on else R.string.protect_value_off), list)
    }
    return context.getString(R.string.shield_level_default_line, listOfNotNull(part(true), part(false)).joinToString(", "))
}
