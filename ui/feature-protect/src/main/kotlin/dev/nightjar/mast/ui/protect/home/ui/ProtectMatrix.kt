package dev.nightjar.mast.ui.protect.home.ui

import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.protect.RadioAllowance
import dev.nightjar.mast.ui.design.component.protect.RadioMatrixRow

/**
 * The rows of the allowed-radio matrix, one for each SIM, in SIM order.
 *
 * - A generation that the phone does not report is [RadioAllowance.Unknown]. It never reads as allowed.
 * - Encryption shows the lock only when the phone requires encryption on the SIM. When the phone
 *   allows an unencrypted connection, it shows [optionalText]. An unreadable value shows no lock and
 *   no claim.
 * - Wi-Fi calling shows On or Off when the phone reports a fixed mode. A mode that follows the level
 *   gives no value, because the read model does not know whether the radio uses it now.
 *
 * - The connected dot marks the generation that the SIM uses now, from [connected]. A SIM with no entry
 *   has no dot.
 *
 * @param simLabel the name of the SIM at a slot index, for example "SIM 1".
 * @param familiarText the word for Wi-Fi calling that works only on a familiar network.
 * @param optionalText the word for encryption that the phone does not require, or null for no word.
 * @param logsEncrypted true when the modem logs of this phone are encrypted: an unread encryption
 *   value then shows the hidden-logs mark, a neutral fact.
 * @param connected the generation in use now, by SIM slot index.
 */
internal fun allowedMatrixRows(
    allowed: AllowedNow,
    simLabel: (Int) -> String,
    familiarText: String,
    connected: Map<Int, RadioGeneration> = emptyMap(),
    optionalText: String? = null,
    logsEncrypted: Boolean = false,
): List<RadioMatrixRow> = allowed.rows
    .sortedBy { it.sim.index }
    .map { row -> row.toMatrixRow(simLabel(row.sim.index + 1), familiarText, connected[row.sim.index], optionalText, logsEncrypted) }

private fun AllowedRow.toMatrixRow(
    label: String,
    familiarText: String,
    connected: RadioGeneration?,
    optionalText: String?,
    logsEncrypted: Boolean,
): RadioMatrixRow {
    val wifi: Boolean? = when (wifiCalling) {
        WifiCallingMode.OFF -> false
        WifiCallingMode.EVERY_NETWORK, WifiCallingMode.FAMILIAR_ONLY -> true
        WifiCallingMode.FOLLOW_LEVEL, null -> null
    }
    return RadioMatrixRow(
        label = label,
        allowance = RadioGeneration.entries.associate { it.toChart() to stateOf(it).toAllowance() },
        locked = requireEncryption != false,
        encryptionText = optionalText.takeIf { requireEncryption == false },
        modemLogsEncrypted = false,
        wifiCalling = wifi,
        wifiCallingText = familiarText.takeIf { wifiCalling == WifiCallingMode.FAMILIAR_ONLY },
        connected = connected?.toChart(),
    )
}

internal fun RadioGeneration.toChart(): ChartNetworkType = when (this) {
    RadioGeneration.G5 -> ChartNetworkType.FiveG
    RadioGeneration.G4 -> ChartNetworkType.FourG
    RadioGeneration.G3 -> ChartNetworkType.ThreeG
    RadioGeneration.G2 -> ChartNetworkType.TwoG
}

internal fun AllowState.toAllowance(): RadioAllowance = when (this) {
    AllowState.ALLOWED -> RadioAllowance.Allowed
    AllowState.BLOCKED -> RadioAllowance.Blocked
    AllowState.UNKNOWN -> RadioAllowance.Unknown
}
