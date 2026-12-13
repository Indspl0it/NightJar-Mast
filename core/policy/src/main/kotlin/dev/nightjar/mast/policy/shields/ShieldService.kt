package dev.nightjar.mast.policy.shields

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetSet
import javax.inject.Inject

/** The result of [ShieldService.setShield]. */
sealed interface OverrideResult {
    /**
     * The override is in force for [sim] (the device-wide slot for a feature that is not per SIM).
     * [persisted] is false when it could not be stored and lasts only until the app stops.
     */
    data class Stored(val sim: SimSlot, val persisted: Boolean) : OverrideResult

    /** Nothing changed. [reasonKey] is the string resource key that says why. */
    data class Refused(val reasonKey: String) : OverrideResult
}

/**
 * One shield as the shield sheet shows it.
 *
 * @property descriptor The feature descriptor: title, cost text, revert type, restart need,
 *   install level and status.
 * @property availability Whether the feature can work on this phone now.
 * @property override The user override for the SIM, or null when the level applies.
 * @property levelValue The value that the level preset gives, or null when the preset has no entry.
 * @property custom True when an override exists and differs from the level value. The sheet shows
 *   it as "custom" against the level.
 * @property overriddenByLockdown True when an override exists but an active Lockdown wins for now.
 *   The override takes effect again when Lockdown ends.
 */
data class ShieldItem(
    val descriptor: FeatureDescriptor,
    val availability: FeatureAvailability,
    val override: FeatureValue?,
    val levelValue: FeatureValue?,
    val custom: Boolean,
    val overriddenByLockdown: Boolean,
)

/**
 * The shield list of one SIM.
 *
 * @property protect The most common shields, at most [ShieldService.PROTECT_SIZE], for the Protect
 *   screen.
 * @property modemHardening Every other visible shield, for Rules, under Modem hardening.
 */
data class ShieldList(val protect: List<ShieldItem>, val modemHardening: List<ShieldItem>) {
    /** True when an item of the list is custom, so the sheet offers "Reset to level". */
    val hasCustom: Boolean get() = protect.any { it.custom } || modemHardening.any { it.custom }
}

/**
 * Shield overrides and the shield list query.
 *
 * - [setShield] stores a per-SIM override of one feature. A feature that is not per SIM keeps its
 *   override on the device-wide slot. A value other than off for a feature that cannot work now is
 *   refused with the reason and stores nothing; turning a feature off or removing an override is
 *   always allowed. Unknown availability counts as not available.
 * - [resetToLevel] removes every override of one SIM.
 * - [shields] lists the visible shields: the common group, in shield order, up to
 *   [PROTECT_SIZE] for Protect, and every other visible shield for Modem hardening.
 *
 * The merge decides the effect of an override: an active manual Lockdown wins over it, and it
 * applies again when Lockdown ends.
 */
class ShieldService @Inject constructor(
    private val descriptors: FeatureDescriptorSource,
    private val registry: CapabilityRegistry,
    private val store: ShieldOverrideStore,
) {

    /** Sets the override of [featureId] on [sim] to [value], or removes it when [value] is null. */
    suspend fun setShield(sim: SimSlot, featureId: String, value: FeatureValue?): OverrideResult {
        store.load()
        if (!PresetEntry.FEATURE_KEY.matches(featureId)) return OverrideResult.Refused(ShieldReasons.UNKNOWN_FEATURE)
        val descriptor = catalog()[featureId] ?: return OverrideResult.Refused(ShieldReasons.UNKNOWN_FEATURE)
        val slot = if (descriptor.perSim) sim else SimSlot.DEVICE
        refusalOf(descriptor, value)?.let { return OverrideResult.Refused(it) }
        var persisted = store.set(slot, featureId, value)
        if (!descriptor.perSim) {
            // A whole-phone feature has one override, on the device slot. A SIM entry of it is a leftover
            // that no screen shows; it goes, so the store holds the one value that the user set.
            for (sim in store.overrides.value.keys.filter { !it.isDevice && featureId in store.forSim(it) }) {
                persisted = store.set(sim, featureId, null) && persisted
            }
        }
        return OverrideResult.Stored(slot, persisted)
    }

    /**
     * Removes every override of [sim], so the level applies again.
     *
     * @return true when the change is stored, false when it is in force but could not be stored.
     */
    suspend fun resetToLevel(sim: SimSlot): Boolean {
        store.load()
        return store.reset(sim)
    }

    /**
     * The shield list of [sim] at [level]. [presets] gives the level values; [lockdownActive] is
     * true while a manual Lockdown is active for the SIM.
     */
    suspend fun shields(sim: SimSlot, level: Level, presets: PresetSet, lockdownActive: Boolean = false): ShieldList {
        store.load()
        val preset = presets.forLevel(level)
        val visible = catalog().values.filter { it.shield.visible }
        val items = visible.associateWith { descriptor ->
            val override = store.forSim(if (descriptor.perSim) sim else SimSlot.DEVICE)[descriptor.id]
            val entry = preset.entry(descriptor.id)
            val levelValue = entry?.value
            // A conditional preset cell has two level values; an override equal to either is not custom.
            val custom = override != null && override != levelValue && override != entry?.whenUnmet
            ShieldItem(
                descriptor = descriptor,
                availability = availabilityOf(descriptor),
                override = override,
                levelValue = levelValue,
                custom = custom,
                overriddenByLockdown = override != null && lockdownActive,
            )
        }
        val common = visible.filter { it.shield.group == ShieldGroup.COMMON }.sortedWith(SHIELD_ORDER)
        val protect = common.take(PROTECT_SIZE)
        val rest = visible.filter { it !in protect }
            .sortedWith(compareBy<FeatureDescriptor> { it.shield.group.ordinal }.then(SHIELD_ORDER))
        return ShieldList(
            protect = protect.map { items.getValue(it) },
            modemHardening = rest.map { items.getValue(it) },
        )
    }

    /** The valid descriptors by ID. A descriptor with problems or a repeated ID is skipped. */
    private suspend fun catalog(): Map<String, FeatureDescriptor> {
        val out = LinkedHashMap<String, FeatureDescriptor>()
        for (descriptor in descriptors.descriptors()) {
            if (descriptor.problems().isNotEmpty()) {
                NjLog.w(TAG, "The feature descriptor ${descriptor.id} has problems and is skipped.")
                continue
            }
            if (out.putIfAbsent(descriptor.id, descriptor) != null) {
                NjLog.w(TAG, "A second feature descriptor with the ID ${descriptor.id} is skipped.")
            }
        }
        return out
    }

    /**
     * The reason key why [setShield] refuses [value] for [featureId] now, or null when it takes it. It
     * stores nothing. A group setting asks this before it sets its parts, so a refusal costs no write.
     */
    suspend fun refusalOf(featureId: String, value: FeatureValue?): String? {
        if (!PresetEntry.FEATURE_KEY.matches(featureId)) return ShieldReasons.UNKNOWN_FEATURE
        val descriptor = catalog()[featureId] ?: return ShieldReasons.UNKNOWN_FEATURE
        return refusalOf(descriptor, value)
    }

    /**
     * True when [featureId] is absent on this phone: the phone's capabilities say that it does not work here.
     * A missing install level, a design-only feature or an availability that is not known yet is not absent:
     * each of those can change on this phone.
     */
    suspend fun isAbsentOnThisPhone(featureId: String): Boolean {
        val descriptor = catalog()[featureId] ?: return false
        if (descriptor.minInstallLevel !in registry.installLevels.value) return false
        if (descriptor.status == FeatureStatus.DESIGN) return false
        val availability = registry.resolve(descriptor.requires)
        return availability is FeatureAvailability.Unavailable && availability.status == AvailabilityStatus.UNAVAILABLE
    }

    /** The refusal reason key of [value] for [descriptor], or null. Off and no override are always taken. */
    private fun refusalOf(descriptor: FeatureDescriptor, value: FeatureValue?): String? {
        if (value == null || value == FeatureValue.Off) return null
        val availability = availabilityOf(descriptor)
        return if (availability is FeatureAvailability.Available) null else reasonOf(availability)
    }

    /**
     * Whether [descriptor] can work now: the install level must be present, the feature must not be
     * a design only, and the capability registry must find its requirement available.
     */
    private fun availabilityOf(descriptor: FeatureDescriptor): FeatureAvailability {
        if (descriptor.minInstallLevel !in registry.installLevels.value) {
            return FeatureAvailability.Unavailable(
                blockedBy = null,
                status = AvailabilityStatus.UNAVAILABLE,
                reasonKey = ShieldReasons.INSTALL_LEVEL,
                requiredLevel = descriptor.minInstallLevel,
            )
        }
        if (descriptor.status == FeatureStatus.DESIGN) {
            return FeatureAvailability.Unavailable(
                blockedBy = null,
                status = AvailabilityStatus.UNAVAILABLE,
                reasonKey = ShieldReasons.NOT_READY,
                requiredLevel = null,
            )
        }
        return registry.resolve(descriptor.requires)
    }

    private fun reasonOf(availability: FeatureAvailability): String = when (availability) {
        is FeatureAvailability.Unavailable -> availability.reasonKey
        FeatureAvailability.Unknown -> ShieldReasons.AVAILABILITY_UNKNOWN
        is FeatureAvailability.Available -> ShieldReasons.AVAILABILITY_UNKNOWN
    }

    companion object {
        /** The number of shields on the Protect screen. */
        const val PROTECT_SIZE: Int = 6

        private const val TAG: String = "ShieldService"

        private val SHIELD_ORDER: Comparator<FeatureDescriptor> =
            compareBy<FeatureDescriptor> { it.shield.order }.thenBy { it.id }
    }
}

/** The string resource keys of the shield module (`strings_policy_shields.xml`). */
object ShieldReasons {
    /** No feature descriptor has the ID. */
    const val UNKNOWN_FEATURE: String = "policy_shields_reason_unknown_feature"

    /** The capability registry cannot tell yet whether the feature works. */
    const val AVAILABILITY_UNKNOWN: String = "policy_shields_reason_availability_unknown"

    /** The feature needs an install level that is not present. */
    const val INSTALL_LEVEL: String = "policy_shields_reason_install_level"

    /** The feature is a design only and does not work yet. */
    const val NOT_READY: String = "policy_shields_reason_not_ready"
}
