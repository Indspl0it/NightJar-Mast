package dev.nightjar.mast.ui.onboarding.check.vm

import androidx.compose.ui.unit.dp
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckContent
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckRules
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.DeviceInfo
import dev.nightjar.mast.ui.onboarding.check.model.FeatureAvailability
import dev.nightjar.mast.ui.onboarding.check.model.PermissionStates
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the device check in the shared matrix (dark and light): the design fixture (root granted, 4 of 5,
 * no location), no root, tier T4, the check still running, all permissions granted, and permissions blocked
 * for good. The device data is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h1400dp-xxhdpi")
class DeviceCheckGoldenTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val device = DeviceInfo("OnePlus 13", "CPH2649_16.0.0.100")

    private fun probe(tier: Tier, root: RootState, boot: Boolean = false, lsposed: Boolean = false) = ProbeSnapshot.Done(
        ProbeResult(
            tier = tier,
            root = root,
            modemData = CapabilityCheck(available = tier != Tier.T5),
            radioControl = CapabilityCheck(available = true),
            bootModuleInstalled = boot,
            lsposedActive = lsposed,
            features = listOf(
                FeatureAvailability("network_downgrade", "Network downgrade watch", true, worksWithoutRoot = true),
            ),
        ),
    )

    private fun golden(name: String, state: DeviceCheckUiState) =
        screenshots.njScreenshot("device_check_$name", height = 1400.dp) {
            DeviceCheckContent(state, {}, {}, {}, {}, {}, animate = false)
        }

    @Test
    fun rootGranted() = golden("root_granted", DeviceCheckRules.build(probe(Tier.T1, RootState.GRANTED), PermissionStates(notifications = true, location = false), device))

    @Test
    fun noRoot() = golden("no_root", DeviceCheckRules.build(probe(Tier.T5, RootState.DENIED), PermissionStates(notifications = true, location = false), device))

    @Test
    fun t4() = golden("t4", DeviceCheckRules.build(probe(Tier.T4, RootState.GRANTED), PermissionStates(notifications = true, location = false), device))

    @Test
    fun running() = golden("running", DeviceCheckRules.build(ProbeSnapshot.Running, PermissionStates(notifications = true, location = false), device))

    @Test
    fun noPermissions() = golden("no_permissions", DeviceCheckRules.build(probe(Tier.T1, RootState.GRANTED), PermissionStates(notifications = false, location = false), device))

    @Test
    fun allPermissions() = golden("all_permissions", DeviceCheckRules.build(probe(Tier.T1, RootState.GRANTED), PermissionStates(notifications = true, location = true), device))

    @Test
    fun addonsActive() = golden(
        "addons_active",
        DeviceCheckRules.build(
            probe(Tier.T1, RootState.GRANTED, boot = true, lsposed = true),
            PermissionStates(notifications = true, location = true),
            device,
        ),
    )

    @Test
    fun failed() = golden(
        "failed",
        DeviceCheckRules.build(ProbeSnapshot.Failed(null), PermissionStates(notifications = true, location = false), device),
    )

    @Test
    fun permissionsBlocked() = golden(
        "permissions_blocked",
        DeviceCheckRules.build(
            probe(Tier.T1, RootState.GRANTED),
            PermissionStates(
                notifications = false,
                location = false,
                notificationsBlocked = true,
                locationBlocked = true,
            ),
            device,
        ),
    )
}
