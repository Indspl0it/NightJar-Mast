package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures

/** The target of the "VoLTE and Wi-Fi calling" feature on one SIM. */
internal object VolteKillTarget {
    fun of(slot: Int): Target = Target(RootToggleFeatures.VOLTE_VOWIFI_ID, SimSlot(slot))
}
