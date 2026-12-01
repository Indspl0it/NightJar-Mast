package dev.nightjar.mast.ui.onboarding.check.model

import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier

/** The headline of the device check. The screen turns it into text. */
sealed interface CheckHeadline {
    /** The probe is still running. */
    data object Checking : CheckHeadline

    /** The probe failed. The screen offers "Try again". */
    data object Failed : CheckHeadline

    /** This build has no probe yet. */
    data object NotAvailable : CheckHeadline

    /** Full protection: tier 1 to 3 with root. */
    data class Full(val phoneName: String) : CheckHeadline

    /** Partial protection: tier 4. */
    data class Partial(val phoneName: String) : CheckHeadline

    /** Basic protection: tier 5, or no root. */
    data class Basic(val phoneName: String) : CheckHeadline
}

/** The core rows, in screen order. */
enum class CheckRowKind { ROOT, MODEM_DATA, RADIO_CONTROL, NOTIFICATIONS, LOCATION }

/** The state of one row. */
enum class RowState {
    /** The check passed. */
    PASSED,

    /** The check did not pass: a permission or root that NightJar needs is not granted. */
    FAILED,

    /**
     * This phone does not offer the part (for example encrypted modem logs or no network type control).
     * That is a normal stock phone, not a fault, so the row reads neutral and never shows a cross.
     */
    NOT_AVAILABLE,

    /** The check is still running. */
    RUNNING,

    /** The app could not check this. */
    NOT_CHECKED,
}

/**
 * The button that a row can show. The two open-settings actions replace the allow actions after the
 * user refused and Android stopped asking.
 */
enum class RowAction { GRANT_ROOT, ALLOW_NOTIFICATIONS, ALLOW_LOCATION, OPEN_NOTIFICATION_SETTINGS, OPEN_APP_SETTINGS }

/**
 * One core row.
 *
 * @property reason the probe's plain reason when the row failed, or null for the screen's own line.
 * @property optional true for a row that never blocks Continue and reads "Optional".
 */
data class CheckRow(
    val kind: CheckRowKind,
    val state: RowState,
    val reason: String? = null,
    val action: RowAction? = null,
    val optional: Boolean = false,
)

/** The optional add-ons. */
enum class AddonKind { BOOT_MODULE, LSPOSED }

/** One add-on row. [present] is null when the state is not known. */
data class AddonRow(val kind: AddonKind, val present: Boolean?)

/**
 * The whole device check screen.
 *
 * @property passed the rows that passed, for the ring.
 * @property total the core rows, for the ring.
 * @property noRootBanner true when root is denied or revoked: the screen shows the
 *   framework-only banner.
 * @property stillWorks the features that work without root, for the banner list.
 * @property needsLsposed the features that need the LSPosed plug-in while it is not active.
 * @property continueEnabled true when the user may continue.
 * @property rootRequired true when Continue waits for root (its description says so).
 * @property tier the probe tier, for the shared text only. It never shows on the screen.
 */
data class DeviceCheckUiState(
    val headline: CheckHeadline,
    val rows: List<CheckRow>,
    val addons: List<AddonRow>,
    val passed: Int,
    val total: Int,
    val noRootBanner: Boolean = false,
    val stillWorks: List<String> = emptyList(),
    val needsLsposed: List<String> = emptyList(),
    val continueEnabled: Boolean,
    val rootRequired: Boolean,
    val tier: Tier? = null,
    val tierDescription: String? = null,
    val features: List<FeatureAvailability> = emptyList(),
    val device: DeviceInfo,
)

/** Builds the screen state from the inputs. Pure, so the rules have unit tests. */
object DeviceCheckRules {

    /**
     * The screen state.
     *
     * @param probe the probe state, or null when this build has no probe.
     */
    fun build(probe: ProbeSnapshot?, permissions: PermissionStates, device: DeviceInfo): DeviceCheckUiState {
        val notifications =
            permissionRow(CheckRowKind.NOTIFICATIONS, permissions.notifications, permissions.notificationsBlocked)
        val location =
            permissionRow(CheckRowKind.LOCATION, permissions.location, permissions.locationBlocked).copy(optional = true)
        return when (probe) {
            null -> unknownState(CheckHeadline.NotAvailable, RowState.NOT_CHECKED, notifications, location, device)
                // No probe in this build: root is not known, not refused. Continue stays open so the
                // app can still be set up, and the screen says what it could not check.
                .copy(continueEnabled = true, rootRequired = false)
            ProbeSnapshot.Running ->
                unknownState(CheckHeadline.Checking, RowState.RUNNING, notifications, location, device)
            is ProbeSnapshot.Failed ->
                unknownState(CheckHeadline.Failed, RowState.NOT_CHECKED, notifications, location, device)
            is ProbeSnapshot.Done -> doneState(probe.result, notifications, location, device)
        }
    }

    private fun permissionRow(kind: CheckRowKind, granted: Boolean, blocked: Boolean): CheckRow {
        val notifications = kind == CheckRowKind.NOTIFICATIONS
        val action = when {
            blocked -> if (notifications) RowAction.OPEN_NOTIFICATION_SETTINGS else RowAction.OPEN_APP_SETTINGS
            notifications -> RowAction.ALLOW_NOTIFICATIONS
            else -> RowAction.ALLOW_LOCATION
        }
        return CheckRow(kind, if (granted) RowState.PASSED else RowState.FAILED, action = action.takeIf { !granted })
    }

    private fun unknownState(
        headline: CheckHeadline,
        state: RowState,
        notifications: CheckRow,
        location: CheckRow,
        device: DeviceInfo,
    ): DeviceCheckUiState {
        val rows = listOf(
            CheckRow(CheckRowKind.ROOT, state),
            CheckRow(CheckRowKind.MODEM_DATA, state),
            CheckRow(CheckRowKind.RADIO_CONTROL, state),
            notifications,
            location,
        )
        return DeviceCheckUiState(
            headline = headline,
            rows = rows,
            addons = listOf(AddonRow(AddonKind.BOOT_MODULE, null), AddonRow(AddonKind.LSPOSED, null)),
            passed = rows.count { it.state == RowState.PASSED },
            total = rows.size,
            continueEnabled = false,
            rootRequired = true,
            device = device,
        )
    }

    private fun doneState(
        result: ProbeResult,
        notifications: CheckRow,
        location: CheckRow,
        device: DeviceInfo,
    ): DeviceCheckUiState {
        val rooted = result.root == RootState.GRANTED
        val rows = listOf(
            CheckRow(
                CheckRowKind.ROOT,
                if (rooted) RowState.PASSED else RowState.FAILED,
                action = RowAction.GRANT_ROOT.takeIf { !rooted },
            ),
            capabilityRow(CheckRowKind.MODEM_DATA, result.modemData),
            capabilityRow(CheckRowKind.RADIO_CONTROL, result.radioControl),
            notifications,
            location,
        )
        val headline = when {
            rooted && result.tier in FULL_TIERS -> CheckHeadline.Full(device.phoneName)
            result.tier == Tier.T4 -> CheckHeadline.Partial(device.phoneName)
            else -> CheckHeadline.Basic(device.phoneName)
        }
        val noRoot = result.root == RootState.DENIED || result.tier == Tier.T5 && !rooted
        val lsposedOff = result.lsposedActive != true
        return DeviceCheckUiState(
            headline = headline,
            rows = rows,
            addons = listOf(
                AddonRow(AddonKind.BOOT_MODULE, result.bootModuleInstalled),
                AddonRow(AddonKind.LSPOSED, result.lsposedActive),
            ),
            passed = rows.count { it.state == RowState.PASSED },
            total = rows.size,
            noRootBanner = noRoot,
            stillWorks = if (noRoot) result.features.filter { it.worksWithoutRoot }.map { it.title } else emptyList(),
            needsLsposed = if (lsposedOff) {
                result.features.filter { it.minInstallLevel == InstallLevel.L3 }.map { it.title }
            } else {
                emptyList()
            },
            continueEnabled = rooted,
            rootRequired = true,
            tier = result.tier,
            tierDescription = result.tierDescription,
            features = result.features,
            device = device,
        )
    }

    private fun capabilityRow(kind: CheckRowKind, check: CapabilityCheck) = CheckRow(
        kind = kind,
        state = if (check.available) RowState.PASSED else RowState.NOT_AVAILABLE,
        reason = check.reason?.takeIf { !check.available && it.isNotBlank() },
    )

    private val FULL_TIERS = setOf(Tier.T1, Tier.T2, Tier.T3)
}
