package dev.nightjar.mast.dal.registry.profile

import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.NvAllowListEntry

/** The names of the three mask sets of every profile, as device layer [MaskSet] values. */
val PROFILE_MASK_SETS: List<MaskSet> = listOf(MaskSet("minimal"), MaskSet("standard"), MaskSet("research"))

/**
 * The modem setting allow-list as device layer entries, one per path, in file order.
 *
 * `applies: live` maps to [NvAllowListEntry.appliesLive]; the
 * values `on_modem_restart` and `unknown` map to false.
 */
fun DeviceProfile.toNvAllowList(): List<NvAllowListEntry> = nvAllowList
    .distinctBy { it.path }
    .map { item ->
        NvAllowListEntry(
            path = item.path,
            writable = item.writable,
            maxBytes = item.maxBytes,
            appliesLive = item.applies == NvApplies.LIVE,
        )
    }

/** The mask set that [name] names (`minimal`, `standard` or `research`), or null for another name. */
fun DeviceProfile.maskSet(name: MaskSet): ProfileMaskSet? = when (name.name) {
    "minimal" -> maskSets.minimal
    "standard" -> maskSets.standard
    "research" -> maskSets.research
    else -> null
}

/**
 * The fields of this profile that plug-ins can read.
 *
 * @param identity What the running phone reports.
 * @param device `Build.DEVICE`.
 * @param sdkInt `Build.VERSION.SDK_INT`.
 */
fun LoadedProfile.toView(identity: DeviceIdentity, device: String, sdkInt: Int): DeviceProfileView = DeviceProfileView(
    profileId = profile.profile,
    manufacturer = identity.manufacturer,
    model = identity.model,
    device = device,
    sdkInt = sdkInt,
)
