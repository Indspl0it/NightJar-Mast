package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.hook.HookHubPort
import dev.nightjar.mast.enforcement.actions.root_toggle.GuardOutcome
import dev.nightjar.mast.enforcement.actions.root_toggle.HeldSetting
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.hook.host.HookConfirmRequest
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.host.PolicyPushResult
import dev.nightjar.mast.hook.plugins.aosp.ims.ImsGuardPolicy
import dev.nightjar.mast.hook.plugins.aosp.ims.ImsSetting
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HubSettingGuardPortTest {
    private class FakeHub : HookHubPort {
        val mutableProcesses = MutableStateFlow<List<HookProcessInfo>>(emptyList())
        override val processes: StateFlow<List<HookProcessInfo>> = mutableProcesses
        val snapshots = mutableListOf<PolicySnapshot>()

        override fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult {
            snapshots += snapshot
            return PolicyPushResult.ACCEPTED
        }

        override fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) = Unit

        override fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean = true
    }

    private val hub = FakeHub()
    private val appUid = 10234

    private fun TestScope.port(): Pair<HookHubLink, HubSettingGuardPort> {
        val link = HookHubLink(hub, backgroundScope, { 5_000_000_000L }).also { it.start() }
        return link to HubSettingGuardPort(link, appUid)
    }

    private fun phone() = HookProcessInfo(1001, "com.android.phone", "com.android.phone", listOf(HubSettingGuardPort.HOOK_ID), 0, 0, 0, 0)

    private val wfc0 = HeldSetting(RootToggle.IMS_WIFI_CALLING, 0)
    private val volte0 = HeldSetting(RootToggle.IMS_VOLTE, 0)
    private val wfc1 = HeldSetting(RootToggle.IMS_WIFI_CALLING, 1)

    @Test
    fun holdsReachTheHookInTheFormThatTheHookReads() = runTest(UnconfinedTestDispatcher()) {
        hub.mutableProcesses.value = listOf(phone())
        val (_, port) = port()

        assertThat(port.hold("volte_vowifi_kill@0", mapOf(wfc0 to false, volte0 to false))).isEqualTo(GuardOutcome.HELD)
        assertThat(port.hold("volte_vowifi_kill@1", mapOf(wfc1 to false))).isEqualTo(GuardOutcome.HELD)

        val holds = ImsGuardPolicy.holdsOf(hub.snapshots.last())
        assertThat(holds.held).containsExactly(
            ImsSetting.WIFI_CALLING to 0, false,
            ImsSetting.VOLTE to 0, false,
            ImsSetting.WIFI_CALLING to 1, false,
        )
        assertThat(holds.writerUids).containsExactly(0, appUid)
    }

    @Test
    fun eachOwnerChangesOnlyItsOwnHoldsAndTheLastReleaseRemovesTheEntry() = runTest(UnconfinedTestDispatcher()) {
        hub.mutableProcesses.value = listOf(phone())
        val (link, port) = port()
        port.hold("volte_vowifi_kill@0", mapOf(wfc0 to false))
        port.hold("volte_vowifi_kill@1", mapOf(wfc1 to false))

        port.hold("volte_vowifi_kill@0", emptyMap())

        assertThat(ImsGuardPolicy.holdsOf(hub.snapshots.last()).held).containsExactly(ImsSetting.WIFI_CALLING to 1, false)

        port.hold("volte_vowifi_kill@1", emptyMap())

        assertThat(link.hookParamsOf(HubSettingGuardPort.HOOK_ID)).isNull()
        assertThat(ImsGuardPolicy.holdsOf(hub.snapshots.last()).held).isEmpty()
    }

    @Test
    fun theSameHoldsAgainSendNothing() = runTest(UnconfinedTestDispatcher()) {
        hub.mutableProcesses.value = listOf(phone())
        val (_, port) = port()
        port.hold("volte_vowifi_kill@0", mapOf(wfc0 to false))
        val pushes = hub.snapshots.size

        assertThat(port.hold("volte_vowifi_kill@0", mapOf(wfc0 to false))).isEqualTo(GuardOutcome.HELD)
        // A release of an owner that holds nothing sends nothing either.
        assertThat(port.hold("volte_vowifi_kill@1", emptyMap())).isEqualTo(GuardOutcome.HELD)

        assertThat(hub.snapshots.size).isEqualTo(pushes)
    }

    @Test
    fun settingsWithoutAGuardAndDeviceWideSettingsAreLeftOut() {
        val params = HubSettingGuardPort.paramsOf(
            "require_encryption@d",
            mapOf(HeldSetting(RootToggle.NULL_CIPHER_AND_INTEGRITY, null) to false, HeldSetting(RootToggle.IMS_VOLTE, null) to false),
        )

        assertThat(params).isEmpty()
    }

    @Test
    fun withoutAHookedProcessTheHoldsWaitInTheLink() = runTest(UnconfinedTestDispatcher()) {
        val (link, port) = port()

        assertThat(port.hold("volte_vowifi_kill@0", mapOf(wfc0 to false))).isEqualTo(GuardOutcome.NO_HOOK)
        assertThat(link.hookParamsOf(HubSettingGuardPort.HOOK_ID)).containsEntry("hold.wfc.0.volte_vowifi_kill@0", "0")
    }

    @Test
    fun anOwnerWithADotIsRefused() = runTest(UnconfinedTestDispatcher()) {
        val (_, port) = port()

        assertThat(port.hold("bad.owner", mapOf(wfc0 to false))).isEqualTo(GuardOutcome.FAILED)
    }
}
