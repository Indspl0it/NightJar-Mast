package dev.nightjar.mast.ui.protect.lockdown

import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.ui.design.component.protect.RadioMatrixRow
import dev.nightjar.mast.ui.protect.home.ui.toAllowance
import dev.nightjar.mast.ui.protect.home.ui.toChart

/**
 * The generations that lockdown allows: encrypted 4G and 5G only. The preview never claims more than
 * the lockdown level states.
 */
private val LOCKDOWN_ALLOWED: Set<RadioGeneration> = setOf(RadioGeneration.G5, RadioGeneration.G4)

/**
 * The rows of the allowed-radio preview in the lockdown sheet: what each SIM allows after lockdown, with
 * the cells that lockdown changes marked.
 *
 * - [simIndex] limits the preview to one SIM. Null shows every SIM that the read model lists. A SIM that
 *   the read model does not list gives no row, because nothing is known about it.
 * - A generation whose state now is not known counts as changed, because lockdown sets it.
 * - Encryption shows "Required" after lockdown. Wi-Fi calling stays what it is now: the preview does not
 *   guess a change that the level does not make.
 *
 * @param simLabel the SIM name for a number counted from one, for example "SIM 1".
 * @param requiredText the word after the lock in the Encryption column.
 */
internal fun lockdownPreviewRows(
    allowed: AllowedNow,
    simIndex: Int?,
    simLabel: (Int) -> String,
    requiredText: String,
): List<RadioMatrixRow> = allowed.rows
    .filter { simIndex == null || it.sim.index == simIndex }
    .sortedBy { it.sim.index }
    .map { row ->
        val target = RadioGeneration.entries.associateWith { generation ->
            if (generation in LOCKDOWN_ALLOWED) AllowState.ALLOWED else AllowState.BLOCKED
        }
        val changed = RadioGeneration.entries.filter { row.stateOf(it) != target.getValue(it) }
        RadioMatrixRow(
            label = simLabel(row.sim.index + 1),
            allowance = target.entries.associate { (generation, state) -> generation.toChart() to state.toAllowance() },
            locked = true,
            encryptionText = requiredText,
            wifiCalling = when (row.wifiCalling) {
                WifiCallingMode.OFF -> false
                WifiCallingMode.EVERY_NETWORK, WifiCallingMode.FAMILIAR_ONLY -> true
                WifiCallingMode.FOLLOW_LEVEL, null -> null
            },
            changedTypes = changed.map { it.toChart() }.toSet(),
        )
    }
