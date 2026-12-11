package dev.nightjar.mast.oem.oplus.ext

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.fakes.extra.FakeHookPolicyChannel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.oem.oplus.keylog.KeyLogPayload
import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import dev.nightjar.mast.oem.oplus.ril.OplusScenes
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioMethod
import dev.nightjar.mast.oem.oplus.ui.ExtraState
import dev.nightjar.mast.oem.oplus.ui.OplusFakeBsContribution
import dev.nightjar.mast.oem.oplus.ui.OplusHealthSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OplusExtensionTest {
    // A profile that lists every method, so each served RIL capability can be checked.
    private val oplusFacts = OplusProfileFacts(
        OplusExtension.VENDOR,
        KeyLogTypes(fakeBsBlocked = 70, frequentPaging = 141),
        subsysMethods = SubsysRadioMethod.entries.map { it.methodName }.toSet(),
        sceneIds = mapOf(OplusScenes.IGNORE_23G_REDIRECT to 102L),
    )
    private val profiles = OplusProfileSource { id -> if (id == OPLUS_PROFILE) oplusFacts else OplusProfileFacts(null, KeyLogTypes.NONE) }
    private val hooks = FakeHookPolicyChannel(HookState.ACTIVE)
    private val hookEvents = MutableSharedFlow<NormalizedEvent>(replay = 16)

    private fun extension(
        profileSource: OplusProfileSource? = profiles,
        channel: FakeHookPolicyChannel? = hooks,
        events: OplusHookEventSource? = OplusHookEventSource { hookEvents },
    ) = OplusExtension(profileSource, channel, events) { 5_000L }

    private fun view(id: String) = DeviceProfileView(id, "OnePlus", "CPH2649", "test", 35)

    private fun ctx(id: String? = OPLUS_PROFILE, level: InstallLevel = InstallLevel.L3) =
        ProbeContext(installLevel = level, sims = listOf(SimSlot(0)), profile = id?.let { view(it) })

    private fun ok(hook: String) = PipelineHealth(component = PipelineHealth.Component.COMPONENT_HOOK, component_id = hook, state = PipelineHealth.State.STATE_OK)

    private fun degraded(hook: String) = ok(hook).copy(state = PipelineHealth.State.STATE_DEGRADED)

    private fun healthy() {
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))
        hooks.setHookStatus(OplusExtension.SUBSYS_RADIO_HOOK, ok(OplusExtension.SUBSYS_RADIO_HOOK))
    }

    private fun keyLog(type: Int, errcode: Int) = NormalizedEvent(
        seq = 9,
        ts_elapsed_ns = 1_000,
        sim = 0,
        source = Source.SOURCE_OKL,
        generic_event = GenericEvent(
            type = KeyLogPayload.EVENT_TYPE,
            fields = mapOf(KeyLogPayload.FIELD_TYPE to type.toString(), KeyLogPayload.FIELD_ERRCODE to errcode.toString()),
        ),
    )

    @Test
    fun anotherProfileLeavesTheExtensionOffAndEveryCapabilityUnavailable() = runTest {
        healthy()
        val ext = extension()

        assertThat(ext.matches(view("generic_aosp"))).isFalse()
        val probe = ext.probe(ctx("generic_aosp"))

        assertThat(probe.keys).containsExactlyElementsIn(OplusExtension.CAPABILITIES)
        assertThat(probe.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNAVAILABLE)
        assertThat(probe.values.map { it.reasonKey }.toSet()).containsExactly(CapabilityReasons.OEM_ABSENT)
        assertThat(ext.uiContributionIds()).isEmpty()
        assertThat(ext.actions()).isEmpty()
        ext.events().test {
            hookEvents.emit(keyLog(70, 300))
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun withoutAProfileSourceOrAProfileTheExtensionNeverActivates() = runTest {
        val noSource = extension(profileSource = null)

        assertThat(noSource.matches(view(OPLUS_PROFILE))).isFalse()
        assertThat(noSource.probe(ctx()).values.map { it.reasonKey }.toSet()).containsExactly(CapabilityReasons.OEM_ABSENT)
        val failing = extension(profileSource = { throw IllegalStateException("profile store broken") })
        assertThat(failing.matches(view(OPLUS_PROFILE))).isFalse()
        val active = extension()
        active.probe(ctx())
        active.probe(ctx(id = null))
        assertThat(active.active.value).isNull()
    }

    @Test
    fun withoutTheHookModuleOrBelowL3EveryCapabilityNeedsLsposed() = runTest {
        for (probe in listOf(extension(channel = null).probe(ctx()), extension().probe(ctx(level = InstallLevel.L2)))) {
            assertThat(probe.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNAVAILABLE)
            assertThat(probe.values.map { it.reasonKey }.toSet()).containsExactly(CapabilityReasons.NEEDS_LSPOSED)
            assertThat(probe.values.map { it.requiredLevel }.toSet()).containsExactly(InstallLevel.L3)
        }
        hooks.setState(HookState.ABSENT)
        assertThat(extension().probe(ctx()).values.map { it.reasonKey }.toSet()).containsExactly(CapabilityReasons.NEEDS_LSPOSED)
    }

    @Test
    fun anActiveExtensionWithHealthyHooksServesEveryCapabilityAndTheHealthLine() = runTest {
        healthy()
        val ext = extension()

        assertThat(ext.matches(view(OPLUS_PROFILE))).isTrue()
        val probe = ext.probe(ctx())

        assertThat(probe.filterKeys { it != OplusRilCapabilities.PSEUDO_CELL }.values.map { it.status }.toSet())
            .containsExactly(AvailabilityStatus.AVAILABLE)
        assertThat(probe.getValue(OplusRilCapabilities.PSEUDO_CELL).reasonKey).isEqualTo(OplusExtension.NOT_IMPLEMENTED_REASON)
        assertThat(ext.uiContributionIds())
            .containsExactly(OplusHealthSummary.CONTRIBUTION_ID, OplusFakeBsContribution.CONTRIBUTION_ID)
        assertThat(OplusHealthSummary.from(probe)).isEqualTo(OplusHealthSummary(ExtraState.ON, ExtraState.ON))
        assertThat(OplusHealthSummary.SLOT_ID).isEqualTo("health.below_sim")
    }

    @Test
    fun anUnresolvedHookMakesItsCapabilitiesUnavailableWithTheHookName() = runTest {
        hooks.setHookStatus(OplusExtension.SUBSYS_RADIO_HOOK, ok(OplusExtension.SUBSYS_RADIO_HOOK))
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, degraded(OplusExtension.KEYLOG_HOOK))

        val probe = extension().probe(ctx())

        assertThat(probe.getValue(OplusExtension.FAKE_BS_BLOCKED).reasonKey).isEqualTo("hook_unresolved:oplus_keylog")
        assertThat(probe.getValue(OplusExtension.FREQUENT_PAGING).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(probe.getValue(OplusRilCapabilities.FILTER_ARFCN).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(OplusHealthSummary.from(probe)).isEqualTo(OplusHealthSummary(ExtraState.OFF, ExtraState.ON))
    }

    @Test
    fun aHookThatIsNotInstalledAnywhereIsUnresolved() = runTest {
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))

        val probe = extension().probe(ctx())

        assertThat(probe.getValue(OplusRilCapabilities.LOCK_CELL).reasonKey).isEqualTo("hook_unresolved:oplus_subsys_radio")
        assertThat(probe.getValue(OplusExtension.FAKE_BS_BLOCKED).status).isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun theRilCapabilitiesFollowTheSubsysRadioHookAndNeedNoOtherHook() = runTest {
        // The statuses the hook module reports on an OPLUS phone: the key-log hook and the subsys
        // radio hook. No other OPLUS hook id exists, and none is needed for the RIL capabilities.
        healthy()

        val probe = extension().probe(ctx())

        assertThat(hooks.hookStatuses.value.keys).containsExactly(OplusExtension.KEYLOG_HOOK, OplusExtension.SUBSYS_RADIO_HOOK)
        assertThat(probe.getValue(OplusRilCapabilities.FILTER_ARFCN).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(probe.getValue(OplusRilCapabilities.LOCK_CELL).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(probe.getValue(OplusRilCapabilities.IGNORE_23G).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        // The pseudo-cell mode has no subsys method: it stays unavailable whatever the hook says.
        assertThat(probe.getValue(OplusRilCapabilities.PSEUDO_CELL).reasonKey).isEqualTo(OplusExtension.NOT_IMPLEMENTED_REASON)
        listOf(OplusRilCapabilities.FILTER_ARFCN, OplusRilCapabilities.LOCK_CELL, OplusRilCapabilities.IGNORE_23G, OplusRilCapabilities.PSEUDO_CELL)
            .forEach { assertThat(OplusExtension.hookOf(it)).isEqualTo(OplusExtension.SUBSYS_RADIO_HOOK) }
        assertThat(OplusExtension.hookOf(OplusExtension.FAKE_BS_BLOCKED)).isEqualTo(OplusExtension.KEYLOG_HOOK)
        assertThat(OplusExtension.hookOf(OplusExtension.FREQUENT_PAGING)).isEqualTo(OplusExtension.KEYLOG_HOOK)
    }

    @Test
    fun aSubsysRadioHookWithoutTheRadioFactoryIsALimitNotAFault() = runTest {
        // The subsys hook reports "unresolved" when no radio factory of the profile is in the
        // process: the RIL capabilities are unavailable with the hook name, and the health event
        // is OK with the unresolved detail, never degraded.
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))
        hooks.setHookStatus(
            OplusExtension.SUBSYS_RADIO_HOOK,
            ok(OplusExtension.SUBSYS_RADIO_HOOK).copy(state = PipelineHealth.State.STATE_DOWN, detail_code = "unresolved"),
        )
        val ext = extension()

        val probe = ext.probe(ctx())

        assertThat(probe.getValue(OplusRilCapabilities.IGNORE_23G).reasonKey).isEqualTo("hook_unresolved:oplus_subsys_radio")
        assertThat(probe.getValue(OplusExtension.FAKE_BS_BLOCKED).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        ext.events().test {
            val missing = awaitItem().pipeline_health
            assertThat(missing?.component_id).isEqualTo(OplusExtension.SUBSYS_RADIO_HOOK)
            assertThat(missing?.state).isEqualTo(PipelineHealth.State.STATE_OK)
            assertThat(missing?.detail_code).isEqualTo("hook_unresolved:oplus_subsys_radio")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anUnresolvedHookPublishesAHealthEventAndARecoveryOne() = runTest {
        healthy()
        val ext = extension()
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            expectNoEvents()
            hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, degraded(OplusExtension.KEYLOG_HOOK))
            val down = awaitItem().pipeline_health
            assertThat(down?.component).isEqualTo(PipelineHealth.Component.COMPONENT_HOOK)
            assertThat(down?.component_id).isEqualTo(OplusExtension.KEYLOG_HOOK)
            assertThat(down?.state).isEqualTo(PipelineHealth.State.STATE_DEGRADED)
            assertThat(down?.detail_code).isEqualTo("hook_unresolved:oplus_keylog")
            hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))
            assertThat(awaitItem().pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_OK)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aHookMissingAtStartIsReportedAtOnceAsALimitNotAFault() = runTest {
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))
        val ext = extension()
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            val missing = awaitItem().pipeline_health
            assertThat(missing?.component_id).isEqualTo(OplusExtension.SUBSYS_RADIO_HOOK)
            assertThat(missing?.state).isEqualTo(PipelineHealth.State.STATE_OK)
            assertThat(missing?.detail_code).isEqualTo("hook_unresolved:oplus_subsys_radio")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aHookWhoseTargetIsMissingOnThisFirmwareIsOkWithTheUnresolvedDetail() = runTest {
        healthy()
        val ext = extension()
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            expectNoEvents()
            hooks.setHookStatus(
                OplusExtension.KEYLOG_HOOK,
                ok(OplusExtension.KEYLOG_HOOK).copy(state = PipelineHealth.State.STATE_DOWN, detail_code = "unresolved"),
            )
            val missing = awaitItem().pipeline_health
            assertThat(missing?.state).isEqualTo(PipelineHealth.State.STATE_OK)
            assertThat(missing?.detail_code).isEqualTo("hook_unresolved:oplus_keylog")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun whileTheHookModuleStartsTheCapabilitiesAreUnverified() = runTest {
        hooks.setState(HookState.LOADING)

        val probe = extension().probe(ctx())

        assertThat(probe.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNVERIFIED)
        assertThat(OplusHealthSummary.from(probe)).isEqualTo(OplusHealthSummary(ExtraState.UNKNOWN, ExtraState.UNKNOWN))
    }

    @Test
    fun aKeyLogKindThatTheProfileDoesNotNameIsUnavailable() = runTest {
        healthy()
        val onlyFake = OplusProfileSource { OplusProfileFacts(OplusExtension.VENDOR, KeyLogTypes(fakeBsBlocked = 70, frequentPaging = null)) }

        val probe = extension(profileSource = onlyFake).probe(ctx())

        assertThat(probe.getValue(OplusExtension.FREQUENT_PAGING).reasonKey).isEqualTo(CapabilityReasons.OEM_ABSENT)
        assertThat(probe.getValue(OplusExtension.FAKE_BS_BLOCKED).status).isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun aRilCapabilityIsServedOnlyWhenTheProfileListsEveryMethod() = runTest {
        healthy()
        // The reference build: only the scene methods work with a revert and a read-back.
        val sceneOnly = OplusProfileSource {
            OplusProfileFacts(
                OplusExtension.VENDOR,
                KeyLogTypes(fakeBsBlocked = 70, frequentPaging = 141),
                subsysMethods = setOf("sendSceneMode", "getSceneMode"),
                sceneIds = mapOf(OplusScenes.IGNORE_23G_REDIRECT to 102L),
            )
        }

        val probe = extension(profileSource = sceneOnly).probe(ctx())

        assertThat(probe.getValue(OplusRilCapabilities.IGNORE_23G).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        for (id in listOf(OplusRilCapabilities.FILTER_ARFCN, OplusRilCapabilities.LOCK_CELL)) {
            assertThat(probe.getValue(id).reasonKey).isEqualTo(CapabilityReasons.OEM_ABSENT)
        }
        assertThat(probe.getValue(OplusRilCapabilities.PSEUDO_CELL).reasonKey).isEqualTo(OplusExtension.NOT_IMPLEMENTED_REASON)
        assertThat(OplusHealthSummary.from(probe)).isEqualTo(OplusHealthSummary(ExtraState.ON, ExtraState.ON))
    }

    @Test
    fun theRedirectSkipNeedsTheSceneNumberAndBothSceneMethods() = runTest {
        healthy()
        val noScene = OplusProfileSource {
            OplusProfileFacts(OplusExtension.VENDOR, KeyLogTypes.NONE, subsysMethods = setOf("sendSceneMode", "getSceneMode"))
        }
        val noRead = OplusProfileSource {
            OplusProfileFacts(
                OplusExtension.VENDOR,
                KeyLogTypes.NONE,
                subsysMethods = setOf("sendSceneMode"),
                sceneIds = mapOf(OplusScenes.IGNORE_23G_REDIRECT to 102L),
            )
        }
        val badScene = OplusProfileSource {
            OplusProfileFacts(
                OplusExtension.VENDOR,
                KeyLogTypes.NONE,
                subsysMethods = setOf("sendSceneMode", "getSceneMode"),
                sceneIds = mapOf(OplusScenes.IGNORE_23G_REDIRECT to 0L),
            )
        }

        for (source in listOf(noScene, noRead, badScene)) {
            val probe = extension(profileSource = source).probe(ctx())
            assertThat(probe.getValue(OplusRilCapabilities.IGNORE_23G).reasonKey).isEqualTo(CapabilityReasons.OEM_ABSENT)
        }
    }

    @Test
    fun withoutAHookEventSourceTheKeyLogCapabilitiesAreUnavailable() = runTest {
        healthy()

        val probe = extension(events = null).probe(ctx())

        assertThat(probe.getValue(OplusExtension.FAKE_BS_BLOCKED).reasonKey).isEqualTo(CapabilityReasons.NEEDS_LSPOSED)
        assertThat(probe.getValue(OplusRilCapabilities.FILTER_ARFCN).status).isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun anActiveExtensionNeverPutsKeyLogEventsInItsStream() = runTest {
        // The app puts the translated key-log events on the bus once, through the hook provider.
        // A second copy from the extension would count each key-log message twice.
        healthy()
        val ext = extension()
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            hookEvents.emit(keyLog(70, 300))
            hookEvents.emit(keyLog(141, 0))
            runCurrent()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFailingHookEventSourceDoesNotTouchTheHealthEvents() = runTest {
        hooks.setHookStatus(OplusExtension.KEYLOG_HOOK, ok(OplusExtension.KEYLOG_HOOK))
        val broken = OplusHookEventSource { brokenFlow() }
        val ext = extension(events = broken)
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            assertThat(awaitItem().pipeline_health?.component_id).isEqualTo(OplusExtension.SUBSYS_RADIO_HOOK)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun switchingToAnotherProfileStopsTheEvents() = runTest {
        healthy()
        val ext = extension()
        ext.matches(view(OPLUS_PROFILE))

        ext.events().test {
            ext.matches(view("generic_aosp"))
            hookEvents.emit(keyLog(70, 300))
            runCurrent()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(ext.uiContributionIds()).isEmpty()
    }

    private fun brokenFlow(): Flow<NormalizedEvent> = flow { throw IllegalStateException("hook link closed") }

    private companion object {
        const val OPLUS_PROFILE = "oneplus13_cph2649"
    }
}
