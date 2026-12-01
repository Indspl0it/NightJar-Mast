package dev.nightjar.mast.policy.triggers.wifi

import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The `wifi_trusted` trigger: active while the phone is connected to a familiar Wi-Fi network.
 *
 * It only marks the condition (no feature values), so it can never make a level less strict.
 * The VoWiFi action reads it: in the trusted-only mode, VoWiFi is allowed only while it is active.
 */
class WifiTrustedTrigger(private val monitor: WifiFamiliarityMonitor) : Trigger {
    override val meta: PluginMeta = meta(ID)
    override val kind: TriggerKind = TriggerKind.WIFI

    override fun states(): Flow<TriggerState> = monitor.familiarity
        .map { stateOf(it) }
        .distinctUntilChanged()

    companion object {
        /** The trigger and overlay ID. */
        const val ID: String = "wifi_trusted"

        /** The reason string key while the trigger is active. */
        const val REASON: String = "policy_wifi_trusted_reason"

        /** The reason string key while the trigger is not active. */
        const val REASON_INACTIVE: String = "policy_wifi_trusted_inactive"

        /** The state for [familiarity]: active only for [WifiFamiliarity.FAMILIAR]. */
        fun stateOf(familiarity: WifiFamiliarity): TriggerState = if (familiarity == WifiFamiliarity.FAMILIAR) {
            TriggerState(active = true, overlay = null, reasonKey = REASON, untilWallMs = null)
        } else {
            TriggerState(active = false, overlay = null, reasonKey = REASON_INACTIVE, untilWallMs = null)
        }
    }
}

/**
 * The `wifi_untrusted` trigger: active while the phone is connected to a Wi-Fi network that is not
 * familiar, or when NightJar cannot tell (unknown counts as not familiar). Not active with Wi-Fi
 * off.
 *
 * It only marks the condition (no feature values), so it can never make a level less strict.
 */
class WifiUntrustedTrigger(private val monitor: WifiFamiliarityMonitor) : Trigger {
    override val meta: PluginMeta = meta(ID)
    override val kind: TriggerKind = TriggerKind.WIFI

    override fun states(): Flow<TriggerState> = monitor.familiarity
        .map { stateOf(it) }
        .distinctUntilChanged()

    companion object {
        /** The trigger and overlay ID. */
        const val ID: String = "wifi_untrusted"

        /** The reason string key on a network that is not familiar. */
        const val REASON: String = "policy_wifi_untrusted_reason"

        /** The reason string key when NightJar cannot tell if the network is familiar. */
        const val REASON_UNKNOWN: String = "policy_wifi_unknown_reason"

        /** The reason string key while the trigger is not active. */
        const val REASON_INACTIVE: String = "policy_wifi_untrusted_inactive"

        /** The state for [familiarity]: active for a network that is not familiar or not known. */
        fun stateOf(familiarity: WifiFamiliarity): TriggerState = when (familiarity) {
            WifiFamiliarity.UNFAMILIAR ->
                TriggerState(active = true, overlay = null, reasonKey = REASON, untilWallMs = null)
            WifiFamiliarity.UNKNOWN ->
                TriggerState(active = true, overlay = null, reasonKey = REASON_UNKNOWN, untilWallMs = null)
            WifiFamiliarity.OFF, WifiFamiliarity.FAMILIAR ->
                TriggerState(active = false, overlay = null, reasonKey = REASON_INACTIVE, untilWallMs = null)
        }
    }
}

private fun meta(id: String): PluginMeta = PluginMeta(
    id = id,
    version = 1,
    apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
    requires = emptySet(),
    provides = emptySet(),
)
