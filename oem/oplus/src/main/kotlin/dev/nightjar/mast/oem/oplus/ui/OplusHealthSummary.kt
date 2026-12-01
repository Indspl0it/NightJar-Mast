package dev.nightjar.mast.oem.oplus.ui

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.oem.oplus.R
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities

/** A part of the OPLUS extras that is on, off or not known yet. */
enum class ExtraState {
    /** The part works. */
    ON,

    /** The part does not work on this phone now. */
    OFF,

    /** The probe has not decided yet. Never shown as on. */
    UNKNOWN,
}

/**
 * The Health line "OPLUS extras": whether the key log is on and whether the RIL extensions were
 * found. The Health screen shows it in the [SLOT_ID] slot.
 *
 * @property keyLog on when a key-log capability is available.
 * @property rilExtensions on when a RIL capability is available.
 */
data class OplusHealthSummary(val keyLog: ExtraState, val rilExtensions: ExtraState) {
    /** The text of the key-log part. */
    val keyLogText: Int
        get() = when (keyLog) {
            ExtraState.ON -> R.string.oplus_health_keylog_on
            ExtraState.OFF -> R.string.oplus_health_keylog_off
            ExtraState.UNKNOWN -> R.string.oplus_health_unknown
        }

    /** The text of the RIL part. */
    val rilText: Int
        get() = when (rilExtensions) {
            ExtraState.ON -> R.string.oplus_health_ril_found
            ExtraState.OFF -> R.string.oplus_health_ril_not_found
            ExtraState.UNKNOWN -> R.string.oplus_health_unknown
        }

    companion object {
        /** The ID of the Health contribution of the OPLUS extension. */
        const val CONTRIBUTION_ID: String = "oem.oplus.health"

        /** The Health slot below the SIM cards. */
        const val SLOT_ID: String = "health.below_sim"

        /** The title of the Health line. */
        val TITLE: Int = R.string.oplus_health_title

        private val KEY_LOG = listOf(OplusExtension.FAKE_BS_BLOCKED, OplusExtension.FREQUENT_PAGING)
        private val RIL = listOf(OplusRilCapabilities.FILTER_ARFCN, OplusRilCapabilities.LOCK_CELL, OplusRilCapabilities.IGNORE_23G)

        /**
         * The summary of the probe result [availability]. A part is on when one of its
         * capabilities is available. It is unknown when none is available and one is missing
         * from the map or not probed yet. Otherwise it is off.
         */
        fun from(availability: Map<CapabilityId, Availability>): OplusHealthSummary =
            OplusHealthSummary(stateOf(KEY_LOG, availability), stateOf(RIL, availability))

        /**
         * The summary from the set of [available] capabilities that a host screen gives. A part is
         * on when one of its capabilities is in the set, else off.
         */
        fun fromAvailable(available: Set<CapabilityId>): OplusHealthSummary = OplusHealthSummary(
            keyLog = if (KEY_LOG.any { it in available }) ExtraState.ON else ExtraState.OFF,
            rilExtensions = if (RIL.any { it in available }) ExtraState.ON else ExtraState.OFF,
        )

        private fun stateOf(ids: List<CapabilityId>, availability: Map<CapabilityId, Availability>): ExtraState {
            val statuses = ids.map { availability[it]?.status }
            return when {
                statuses.any { it == AvailabilityStatus.AVAILABLE } -> ExtraState.ON
                statuses.any { it == null || it == AvailabilityStatus.UNVERIFIED } -> ExtraState.UNKNOWN
                else -> ExtraState.OFF
            }
        }
    }
}
