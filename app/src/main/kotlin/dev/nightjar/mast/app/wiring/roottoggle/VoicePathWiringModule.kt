package dev.nightjar.mast.app.wiring.roottoggle

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.policy.PolicySimSlots
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.VoicePathCheck
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.ui.protect.shield.ShieldVoicePath
import javax.inject.Singleton

/**
 * Binds the voice path warning of the shield sheets of VoLTE and 2G: VoLTE off with 2G blocked may
 * leave a SIM with no way to place a call. The warning only informs; no feature is stopped by it.
 */
@Module
@InstallIn(SingletonComponent::class)
object VoicePathWiringModule {
    /** The features whose sheet shows the warning: the two that can cause it. */
    val FEATURES: Set<String> = setOf(RootToggleFeatures.VOLTE_VOWIFI_ID, "block_2g")

    @Provides
    @Singleton
    fun voicePathCheck(toggles: RootTogglePort, masks: AllowedNetworkTypesPort): VoicePathCheck =
        VoicePathCheck(toggles, masks)

    @Provides
    @Singleton
    fun shieldVoicePath(check: VoicePathCheck, @PolicySimSlots slots: List<SimSlot>): ShieldVoicePath =
        ShieldVoicePath { featureId, simIndex -> warns(check, slots, featureId, simIndex) }

    /** True for a feature of [FEATURES] when the SIM of the sheet, or any SIM for the whole phone, has no voice path. */
    internal suspend fun warns(check: VoicePathCheck, slots: List<SimSlot>, featureId: String, simIndex: Int?): Boolean {
        if (featureId !in FEATURES) return false
        val checked = if (simIndex != null) listOf(simIndex) else slots.filter { !it.isDevice }.map { it.index }
        return checked.any { check.noVoicePath(it) }
    }
}
