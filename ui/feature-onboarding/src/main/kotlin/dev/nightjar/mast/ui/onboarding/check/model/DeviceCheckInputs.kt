package dev.nightjar.mast.ui.onboarding.check.model

import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import kotlinx.coroutines.flow.Flow

/**
 * The source of the device check: the capability probe result, the root grant and the add-on
 * states.
 *
 * The frozen API has no probe interface for screens yet, so this module declares this local
 * interface. A later task binds the real probe to it. Until then the binding is absent and the
 * screen shows that the check is not available in this build.
 */
interface DeviceCheckSource {
    /** The probe state. It emits again when the probe runs again or a grant changes. */
    val probe: Flow<ProbeSnapshot>

    /** Runs the probe again, for example after "Try again". */
    suspend fun rerun()

    /** Asks the root manager for a grant. The result arrives through [probe]. */
    suspend fun requestRoot()
}

/** One state of the probe. */
sealed interface ProbeSnapshot {
    /** The probe is still running. */
    data object Running : ProbeSnapshot

    /** The probe could not finish. [reason] is a short plain reason, or null when not known. */
    data class Failed(val reason: String?) : ProbeSnapshot

    /** The probe finished. */
    data class Done(val result: ProbeResult) : ProbeSnapshot
}

/** The root grant state. */
enum class RootState {
    /** Root is granted. */
    GRANTED,

    /** Root was not asked for yet, or the user has not answered. */
    NOT_GRANTED,

    /** The user or the root manager refused root, or revoked it later. */
    DENIED,
}

/**
 * The result of one capability check.
 *
 * @property available true when the phone can do this.
 * @property reason a short plain reason from the probe when [available] is false, or null.
 */
data class CapabilityCheck(val available: Boolean, val reason: String? = null)

/**
 * One feature and whether this phone can run it.
 *
 * @property title the plain feature title from its descriptor.
 * @property available true when every capability the feature needs is met now.
 * @property reason why the feature is not available, or null.
 * @property minInstallLevel the lowest install level the feature needs.
 * @property worksWithoutRoot true when the feature's capabilities are met at the no-root tier.
 */
data class FeatureAvailability(
    val id: String,
    val title: String,
    val available: Boolean,
    val reason: String? = null,
    val minInstallLevel: InstallLevel = InstallLevel.L1,
    val worksWithoutRoot: Boolean = false,
)

/**
 * The finished probe.
 *
 * @property tier the data-source tier.
 * @property root the root grant.
 * @property modemData whether the app can read radio messages from the modem.
 * @property radioControl whether the app can change the network type at the base install level.
 * @property bootModuleInstalled whether the boot module is installed, or null when not known.
 * @property lsposedActive whether the LSPosed plug-in is active, or null when not known.
 * @property features the features from the descriptors, with their availability.
 * @property tierDescription the tier in plain words, for example "Qualcomm, encrypted radio logs".
 */
data class ProbeResult(
    val tier: Tier,
    val root: RootState,
    val modemData: CapabilityCheck,
    val radioControl: CapabilityCheck,
    val bootModuleInstalled: Boolean?,
    val lsposedActive: Boolean?,
    val features: List<FeatureAvailability> = emptyList(),
    val tierDescription: String? = null,
)

/** The phone's name and build, for the headline and the shared text. */
data class DeviceInfo(val phoneName: String, val build: String)

/**
 * The Android permission states that the screen reads.
 *
 * @property notificationsBlocked true when the user refused and Android no longer shows the
 *   question: a new request does nothing, so the row opens the settings.
 * @property locationBlocked the same for location.
 */
data class PermissionStates(
    val notifications: Boolean,
    val location: Boolean,
    val notificationsBlocked: Boolean = false,
    val locationBlocked: Boolean = false,
)
