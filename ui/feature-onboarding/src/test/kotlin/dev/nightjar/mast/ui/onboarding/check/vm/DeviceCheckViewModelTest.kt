package dev.nightjar.mast.ui.onboarding.check.vm

import app.cash.turbine.test
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckViewModel
import dev.nightjar.mast.ui.onboarding.check.model.AddonKind
import dev.nightjar.mast.ui.onboarding.check.model.AddonRow
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.CheckHeadline
import dev.nightjar.mast.ui.onboarding.check.model.CheckRowKind
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckRules
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.DeviceInfo
import dev.nightjar.mast.ui.onboarding.check.model.FeatureAvailability
import dev.nightjar.mast.ui.onboarding.check.model.PermissionStates
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import dev.nightjar.mast.ui.onboarding.check.model.RowAction
import dev.nightjar.mast.ui.onboarding.check.model.RowState
import dev.nightjar.mast.ui.onboarding.check.model.ShareText
import dev.nightjar.mast.ui.onboarding.check.model.ShareWords
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceCheckViewModelTest {

    private val device = DeviceInfo("OnePlus 13", "CPH2649_16.0.0.100")
    private val allowed = PermissionStates(notifications = true, location = false)

    private fun result(
        tier: Tier = Tier.T1,
        root: RootState = RootState.GRANTED,
        lsposed: Boolean? = true,
        features: List<FeatureAvailability> = emptyList(),
    ) = ProbeResult(
        tier = tier,
        root = root,
        modemData = CapabilityCheck(available = tier != Tier.T5),
        radioControl = CapabilityCheck(available = false, reason = "Network type control not found"),
        bootModuleInstalled = false,
        lsposedActive = lsposed,
        features = features,
        tierDescription = "Qualcomm, encrypted radio logs",
    )

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    // ---- Rules ---------------------------------------------------------------------------------

    @Test
    fun tierOneWithRootIsFullProtectionAndContinueIsOpen() {
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result()), allowed, device)
        assertEquals(CheckHeadline.Full("OnePlus 13"), state.headline)
        assertTrue(state.continueEnabled)
        assertEquals(3, state.passed)
        assertEquals(5, state.total)
        val radio = state.rows.single { it.kind == CheckRowKind.RADIO_CONTROL }
        // A part that this phone does not offer reads neutral, never as a failed check.
        assertEquals(RowState.NOT_AVAILABLE, radio.state)
        assertEquals("Network type control not found", radio.reason)
        // A real fault (root or a permission that is not granted) still reads as failed.
        assertEquals(RowState.FAILED, state.rows.single { it.kind == CheckRowKind.LOCATION }.state)
        assertEquals(RowAction.ALLOW_LOCATION, state.rows.single { it.kind == CheckRowKind.LOCATION }.action)
        assertFalse(state.noRootBanner)
    }

    @Test
    fun optionalLocationNotGrantedIsAnOptionalRowAndNotARequiredFault() {
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result()), allowed, device)
        val location = state.rows.single { it.kind == CheckRowKind.LOCATION }
        assertTrue(location.optional)
        // A part that this phone does not offer reads as not available, never as a failed row.
        assertEquals(RowState.NOT_AVAILABLE, state.rows.single { it.kind == CheckRowKind.RADIO_CONTROL }.state)
        // A required permission that is not granted is still a failed row.
        val denied = DeviceCheckRules.build(
            ProbeSnapshot.Done(result()),
            PermissionStates(notifications = false, location = false),
            device,
        )
        val notifications = denied.rows.single { it.kind == CheckRowKind.NOTIFICATIONS }
        assertFalse(notifications.optional)
        assertEquals(RowState.FAILED, notifications.state)
    }

    @Test
    fun aRefusalThatAndroidNoLongerAsksAboutOpensTheSettingsInsteadOfAskingAgain() {
        val blocked = PermissionStates(
            notifications = false,
            location = false,
            notificationsBlocked = true,
            locationBlocked = true,
        )
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result()), blocked, device)

        assertEquals(
            RowAction.OPEN_NOTIFICATION_SETTINGS,
            state.rows.single { it.kind == CheckRowKind.NOTIFICATIONS }.action,
        )
        assertEquals(RowAction.OPEN_APP_SETTINGS, state.rows.single { it.kind == CheckRowKind.LOCATION }.action)
    }

    @Test
    fun aRefusalThatAndroidStillAsksAboutKeepsTheAllowButton() {
        val refused = PermissionStates(notifications = false, location = false)
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result()), refused, device)

        assertEquals(RowAction.ALLOW_NOTIFICATIONS, state.rows.single { it.kind == CheckRowKind.NOTIFICATIONS }.action)
        assertEquals(RowAction.ALLOW_LOCATION, state.rows.single { it.kind == CheckRowKind.LOCATION }.action)
    }

    @Test
    fun aGrantedPermissionShowsNoButtonWhateverTheBlockedFlag() {
        val granted = PermissionStates(
            notifications = true,
            location = true,
            notificationsBlocked = true,
            locationBlocked = true,
        )
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result()), granted, device)

        assertEquals(null, state.rows.single { it.kind == CheckRowKind.NOTIFICATIONS }.action)
        assertEquals(null, state.rows.single { it.kind == CheckRowKind.LOCATION }.action)
    }

    @Test
    fun tierFourIsPartialAndTierFiveIsBasic() {
        val t4 = DeviceCheckRules.build(ProbeSnapshot.Done(result(tier = Tier.T4)), allowed, device)
        assertEquals(CheckHeadline.Partial("OnePlus 13"), t4.headline)
        val t5 = DeviceCheckRules.build(ProbeSnapshot.Done(result(tier = Tier.T5)), allowed, device)
        assertEquals(CheckHeadline.Basic("OnePlus 13"), t5.headline)
    }

    @Test
    fun noRootDisablesContinueAndShowsWhatStillWorks() {
        val features = listOf(
            FeatureAvailability("a", "Network type watch", available = true, worksWithoutRoot = true),
            FeatureAvailability("b", "Fake tower check", available = false, reason = "Needs root"),
        )
        val probe = ProbeSnapshot.Done(result(tier = Tier.T5, root = RootState.DENIED, features = features))
        val state = DeviceCheckRules.build(probe, allowed, device)
        assertFalse(state.continueEnabled)
        assertTrue(state.rootRequired)
        assertTrue(state.noRootBanner)
        assertEquals(listOf("Network type watch"), state.stillWorks)
        assertEquals(RowAction.GRANT_ROOT, state.rows.first().action)
    }

    @Test
    fun inactiveLsposedListsTheFeaturesThatNeedIt() {
        val features = listOf(
            FeatureAvailability("u", "USSD check", available = false, minInstallLevel = InstallLevel.L3),
            FeatureAvailability("c", "Cipher watch", available = true),
        )
        val offProbe = ProbeSnapshot.Done(result(lsposed = false, features = features))
        val off = DeviceCheckRules.build(offProbe, allowed, device)
        assertEquals(listOf("USSD check"), off.needsLsposed)
        assertEquals(AddonRow(AddonKind.LSPOSED, false), off.addons[1])
        val onProbe = ProbeSnapshot.Done(result(lsposed = true, features = features))
        val on = DeviceCheckRules.build(onProbe, allowed, device)
        assertTrue(on.needsLsposed.isEmpty())
    }

    @Test
    fun failedAndRunningProbesKeepContinueClosed() {
        val failed = DeviceCheckRules.build(ProbeSnapshot.Failed("timeout"), allowed, device)
        assertEquals(CheckHeadline.Failed, failed.headline)
        assertFalse(failed.continueEnabled)
        val running = DeviceCheckRules.build(ProbeSnapshot.Running, allowed, device)
        assertEquals(CheckHeadline.Checking, running.headline)
        assertTrue(running.rows.take(3).all { it.state == RowState.RUNNING })
    }

    @Test
    fun noProbeInThisBuildSaysSoAndLetsTheUserContinue() {
        val state = DeviceCheckRules.build(null, allowed, device)
        assertEquals(CheckHeadline.NotAvailable, state.headline)
        assertTrue(state.continueEnabled)
        assertTrue(state.rows.take(3).all { it.state == RowState.NOT_CHECKED })
    }

    @Test
    fun sharedTextKeepsTheTierCodeInTheFooterOnly() {
        val features = listOf(
            FeatureAvailability("b", "Fake tower check", available = false, reason = "Needs the boot module"),
            FeatureAvailability("a", "Cipher watch", available = true),
        )
        val state = DeviceCheckRules.build(ProbeSnapshot.Done(result(features = features)), allowed, device)
        val words = ShareWords("Phone", "Build", "Data source", "Available", "Not available", "Not checked", "Tier")
        val text = ShareText.build(state, words)
        assertEquals(
            listOf(
                "Phone: OnePlus 13",
                "Build: CPH2649_16.0.0.100",
                "Data source: Qualcomm, encrypted radio logs",
                "",
                "Cipher watch: Available",
                "Fake tower check: Not available — Needs the boot module",
                "",
                "Tier: T1",
            ),
            text.lines(),
        )
    }

    // ---- View model ----------------------------------------------------------------------------

    @Test
    fun viewModelFollowsTheProbeAndRequestsRoot() = runTest {
        val source = FakeSource()
        val vm = DeviceCheckViewModel(source, device)
        vm.uiState.test {
            assertEquals(CheckHeadline.Checking, awaitItem().headline)
            source.state.value = ProbeSnapshot.Done(result(root = RootState.NOT_GRANTED))
            assertFalse(awaitItem().continueEnabled)
            vm.grantRoot()
            assertEquals(1, source.rootRequests)
            source.state.value = ProbeSnapshot.Done(result())
            assertTrue(awaitItem().continueEnabled)
            vm.onPermissions(PermissionStates(notifications = true, location = true))
            assertEquals(4, awaitItem().passed)
        }
    }

    @Test
    fun probeErrorGivesTheFailedState() = runTest {
        val vm = DeviceCheckViewModel(ThrowingSource(), device)
        vm.uiState.test {
            var item = awaitItem()
            if (item.headline != CheckHeadline.Failed) item = awaitItem()
            assertIs<CheckHeadline.Failed>(item.headline)
        }
    }

    private class FakeSource : DeviceCheckSource {
        val state = MutableStateFlow<ProbeSnapshot>(ProbeSnapshot.Running)
        var rootRequests = 0
        override val probe: Flow<ProbeSnapshot> = state
        override suspend fun rerun() = Unit
        override suspend fun requestRoot() {
            rootRequests++
        }
    }

    private class ThrowingSource : DeviceCheckSource {
        override val probe: Flow<ProbeSnapshot> = flow { throw IllegalStateException("probe down") }
        override suspend fun rerun() = Unit
        override suspend fun requestRoot() = Unit
    }
}
