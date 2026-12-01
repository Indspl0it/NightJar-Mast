package dev.nightjar.mast.ui.protect.state.simcount

import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The SIM-count rules of the Protect sheets. The policy keeps one row per SIM that is in the phone
 * (plus the row for the whole phone), and the state source sends a new state on each SIM change,
 * so a hot swap shows at once.
 *
 * - Two SIMs or more: a sheet opened for one SIM is for that SIM ("Lock down SIM 2?").
 * - One SIM, no SIM, or a SIM that is not in the phone: the sheet is for the whole phone
 *   ("Lock down?"), with no SIM in the title, and the change applies to the whole phone.
 * - A state that is not known keeps the SIM of the sheet: NightJar does not guess.
 */
object ProtectSimCount {
    /** The SIM slots in the phone, in slot order, or null when the state is not known. */
    fun sims(state: ProtectionState?): List<SimSlot>? =
        state?.policies?.map { it.sim }?.filterNot { it.isDevice }?.distinct()?.sortedBy { it.index }

    /** True when the sheet must name one SIM: the SIM is in the phone and the phone has two or more. */
    fun namesSim(simIndex: Int?, sims: List<SimSlot>?): Boolean = when {
        simIndex == null || simIndex < 0 -> false
        sims == null -> true
        else -> sims.size >= 2 && sims.any { it.index == simIndex }
    }

    /** The slot that a change of the sheet applies to: the SIM when the sheet names it, else the whole phone. */
    fun target(simIndex: Int?, sims: List<SimSlot>?): SimSlot? =
        if (namesSim(simIndex, sims)) simIndex?.let(::SimSlot) else null

    /** The SIM number from 1 for the sheet title, or null for "the whole phone". */
    fun titleNumber(simIndex: Int?, sims: List<SimSlot>?): Int? =
        if (namesSim(simIndex, sims)) simIndex?.plus(1) else null
}
