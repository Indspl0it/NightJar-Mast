package dev.nightjar.mast.ui.status.vm

import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode

/** Builds the Guard row from the journal read model. Pure. */
object GuardRules {
    /**
     * The facts come from the allowed-now matrix: a generation that is blocked, encryption that is
     * required, Wi-Fi calling that is off. A fact holds on every SIM when its list of SIMs is empty.
     * The counts come from the applied rows.
     */
    fun guardOf(applied: List<AppliedRow>, allowed: AllowedNow): GuardLine {
        val rows = allowed.rows
        val facts = listOfNotNull(
            fact(GuardFactKind.NETWORK_2G_OFF, rows) { it.stateOf(RadioGeneration.G2) == AllowState.BLOCKED },
            fact(GuardFactKind.NETWORK_3G_OFF, rows) { it.stateOf(RadioGeneration.G3) == AllowState.BLOCKED },
            fact(GuardFactKind.REQUIRE_ENCRYPTION, rows) { it.requireEncryption == true },
            fact(GuardFactKind.WIFI_CALLING_OFF, rows) { it.wifiCalling == WifiCallingMode.OFF },
        )
        return GuardLine(
            facts = facts,
            applied = applied.count { it.state == AppliedState.APPLIED },
            held = applied.count { it.state == AppliedState.HELD },
            failed = applied.count { it.state == AppliedState.FAILED },
        )
    }

    private fun fact(kind: GuardFactKind, rows: List<AllowedRow>, holds: (AllowedRow) -> Boolean): GuardFact? {
        val matching = rows.filter(holds)
        if (matching.isEmpty()) return null
        val sims = if (matching.size == rows.size) emptyList() else matching.map { it.sim.index + 1 }.sorted()
        return GuardFact(kind, sims)
    }
}
