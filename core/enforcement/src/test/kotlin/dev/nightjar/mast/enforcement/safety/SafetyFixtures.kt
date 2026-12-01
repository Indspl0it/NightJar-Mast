package dev.nightjar.mast.enforcement.safety

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.NvApplies
import dev.nightjar.mast.dal.api.profile.NvRevert
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.enforcement.runtime.ActionFacts
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.PreflightContext
import dev.nightjar.mast.enforcement.runtime.Values

/** Synthetic modem file paths. None of them is a real setting. */
internal object Paths {
    const val ALLOWED: String = "/nv/item_files/modem/test/allowed_item"
    const val READ_ONLY: String = "/nv/item_files/modem/test/read_only_item"
    const val NOT_LISTED: String = "/nv/item_files/modem/test/other_item"
}

/** A device profile with a small allow-list. [profileId] makes it generic or not. */
internal fun profile(profileId: String = ProfileIds.ONEPLUS13_CPH2649): DeviceProfileDetails = DeviceProfileDetails(
    profileId = profileId,
    chipsetBackend = "qualcomm",
    oemExtension = null,
    nvAllowList = listOf(
        entry(Paths.ALLOWED, writable = true, maxBytes = 1),
        entry(Paths.READ_ONLY, writable = false, maxBytes = 4),
    ),
    backupPartitions = listOf("modemst1", "modemst2"),
    gpsConfPaths = emptyList(),
    quirks = emptySet(),
    maskSets = emptySet(),
    noteKeys = emptyList(),
)

private fun entry(path: String, writable: Boolean, maxBytes: Int): NvAllowEntry = NvAllowEntry(
    path = path,
    encoding = "u8",
    maxBytes = maxBytes,
    writable = writable,
    applies = NvApplies.LIVE,
    revert = NvRevert.RESTORE_PREV,
)

/** A preflight context for a plan with [mechanism] that writes [newValue]. */
internal fun contextFor(mechanism: String, newValue: String = Values.NEW): PreflightContext {
    val action = FakeAction(FakeDevice())
    return PreflightContext(
        action = ActionFacts.of(action),
        plan = Plan(
            target = action.target(),
            previousValue = Values.PREV,
            previousAbsent = false,
            newValue = newValue,
            mechanism = mechanism,
        ),
        txn = TxnId(77),
        trigger = "policy",
    )
}

/** [inner] with every plan made through [mechanism]. Apply and the other steps stay [inner]'s. */
internal class MechanismAction(
    private val inner: FakeAction,
    private val mechanism: String,
) : ActionPlugin by inner {
    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        inner.calls += "plan"
        return PlanOutcome.of(desired, actual, mechanism)
    }
}
