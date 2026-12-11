package dev.nightjar.mast.app.wiring.capabilities

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readmodels.RegistryProtectionStateReader
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.profile.NvApplies
import dev.nightjar.mast.dal.registry.profile.NvRevert
import dev.nightjar.mast.dal.registry.profile.ProfileNvItem
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ControlCapabilitiesTest {

    private val disable2g = CapabilityId("ctl.net_type.disable_2g")
    private val disable3g = CapabilityId("ctl.net_type.disable_3g")
    private val allowedTypes = CapabilityId("ctl.net_type.allowed_types")
    private val cipher = CapabilityId("ctl.cipher.require")
    private val transparency = CapabilityId("ctl.transparency.enable")
    private val vowifi = CapabilityId("ctl.ims.vowifi")
    private val nvWrite = CapabilityId("ctl.nv.write")
    private val nvDelete = CapabilityId("ctl.nv.delete")
    private val nvWriteLive = CapabilityId("ctl.nv.write_live")
    private val backup = CapabilityId("ctl.backup.partitions")
    private val diagMask = CapabilityId("ctl.diag.mask")
    private val modemRestart = CapabilityId("ctl.modem.restart")
    private val firewall = CapabilityId("ctl.firewall.egress")
    private val rootCap = CapabilityId("ctl.test.root")
    private val hookExample = CapabilityId("ctl.hook.example")

    /** Two writable settings, one live, and two backup partitions. */
    private val writableProfile = ControlProfileFacts(writableSettings = 2, liveWritableSettings = 1, backupPartitions = 2)

    /** Settings on the allow-list, all marked read-only, and backup partitions. */
    private val readOnlyProfile = ControlProfileFacts(writableSettings = 0, liveWritableSettings = 0, backupPartitions = 8)

    private fun facts(
        root: Boolean = true,
        bridge: BridgeAvailabilityState = BridgeAvailabilityState.UP,
        hook: Boolean = false,
        broken: Set<String> = emptySet(),
        profile: ControlProfileFacts = writableProfile,
        sdk: Int = 35,
    ) = ControlFacts(root, bridge, hook, broken, profile, sdk)

    // Root binder

    @Test
    fun withoutRootEveryRootBinderControlNeedsRoot() {
        val claims = RootBinderControls.claims(facts(root = false))

        assertThat(claims.keys).isEqualTo(RootBinderControls.capabilities)
        assertThat(claims.values.toSet()).containsExactly(ControlClaims.NEEDS_ROOT)
    }

    @Test
    fun withRootEveryRootBinderControlIsAvailable() {
        val claims = RootBinderControls.claims(facts())

        assertThat(claims.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.AVAILABLE)
        assertThat(claims.keys).containsAtLeast(disable2g, disable3g, allowedTypes, cipher, transparency, vowifi)
    }

    @Test
    fun aBrokenAllowedTypesMethodFailsAllThreeNetworkTypeControlsOnly() {
        val claims = RootBinderControls.claims(facts(broken = setOf("setAllowedNetworkTypesForReason")))

        assertThat(claims[allowedTypes]).isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(claims[disable2g]).isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(claims[disable3g]).isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(claims[cipher]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun aBrokenWifiCallingMethodFailsWifiCallingOnly() {
        val claims = RootBinderControls.claims(facts(broken = setOf("setVoWiFiSettingEnabled")))

        assertThat(claims[vowifi]).isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(claims[disable2g]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun identifierDisclosureNeedsAndroid15() {
        val claims = RootBinderControls.claims(facts(sdk = RootBinderControls.TRANSPARENCY_MIN_SDK - 1))

        assertThat(claims[transparency]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(claims[transparency]?.reasonKey).isEqualTo(ControlReasons.ANDROID_TOO_OLD)
        assertThat(claims[cipher]).isEqualTo(ControlClaims.AVAILABLE)
    }

    // Bridge writer

    @Test
    fun theBridgeControlsWaitWhileTheBridgeIsNotConnected() {
        for (state in listOf(BridgeAvailabilityState.CONNECTING, BridgeAvailabilityState.DOWN, BridgeAvailabilityState.UNKNOWN)) {
            val claims = BridgeWriterControls.claims(facts(bridge = state))

            assertThat(claims.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNVERIFIED)
            assertThat(claims.values.map { it.reasonKey }.toSet()).containsExactly(ControlReasons.BRIDGE_NOT_CONNECTED)
        }
        assertThat(BridgeWriterControls.claims(facts(root = false)).values.toSet()).containsExactly(ControlClaims.NEEDS_ROOT)
    }

    @Test
    fun aConnectedBridgeWithWritableProfileSettingsGivesEveryBridgeControl() {
        val claims = BridgeWriterControls.claims(facts())

        assertThat(claims).isEqualTo(BridgeWriterControls.capabilities.associateWith { ControlClaims.AVAILABLE })
        assertThat(claims.keys).containsExactly(nvWrite, nvDelete, nvWriteLive, backup, diagMask)
    }

    @Test
    fun aLocationControlIsPresentOnlyWhenTheDeviceDataMapsItsFeature() {
        val mdt = CapabilityId("ctl.location.mdt")
        val lpp = CapabilityId("ctl.location.lpp")
        val legacy = CapabilityId("ctl.location.supl_legacy")
        val mapped = writableProfile.copy(nvFeatures = setOf("disable_mdt"))

        val claims = NvLocationControls.claims(facts(profile = mapped))

        assertThat(claims[mdt]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(claims[lpp]?.reasonKey).isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        assertThat(claims[legacy]?.reasonKey).isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        // Mapped but read-only, as on the reference phone: not present.
        val readOnly = readOnlyProfile.copy(nvFeatures = setOf("disable_mdt"))
        assertThat(NvLocationControls.claims(facts(profile = readOnly))[mdt]?.reasonKey)
            .isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        assertThat(NvLocationControls.claims(facts(root = false)).values.toSet()).containsExactly(ControlClaims.NEEDS_ROOT)
    }

    @Test
    fun everyMappedLocationControlIsAvailableAlsoWhenItsSettingsApplyAtTheNextModemRestart() {
        val lpp = CapabilityId("ctl.location.lpp")
        val legacy = CapabilityId("ctl.location.supl_legacy")
        val mapped = writableProfile.copy(nvFeatures = setOf("lpp_gating", "legacy_positioning_knobs"))

        // No live proof is needed: a setting that applies at the next modem restart is a plain apply and revert.
        val claims = NvLocationControls.claims(facts(profile = mapped))
        assertThat(claims[lpp]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(claims[legacy]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun aFeatureIsLiveOnlyWhenEveryFileIsAWritableLiveAllowListEntry() {
        val live = "/nv/item_files/a/live"
        val restart = "/nv/item_files/a/restart"
        fun item(path: String, applies: NvApplies, writable: Boolean = true) =
            ProfileNvItem(path, "u8", 1, writable, applies, NvRevert.RESTORE_PREV)
        val allowList = listOf(
            item(live, NvApplies.LIVE),
            item(restart, NvApplies.ON_MODEM_RESTART),
            item("/nv/item_files/a/locked", NvApplies.LIVE, writable = false),
        )
        val mapped = mapOf(
            "all_live" to listOf(live),
            "mixed" to listOf(live, restart),
            "locked" to listOf("/nv/item_files/a/locked"),
            "empty" to emptyList(),
        )

        assertThat(ControlProfileFacts.liveFeaturesOf(allowList, mapped)).containsExactly("all_live")
        assertThat(ControlProfileFacts.liveFeaturesOf(emptyList(), mapped)).isEmpty()
    }

    @Test
    fun aProfileWithOnlyReadOnlySettingsGivesNoSettingWriteButStillTheBackup() {
        val claims = BridgeWriterControls.claims(facts(profile = readOnlyProfile))

        for (id in listOf(nvWrite, nvDelete, nvWriteLive)) {
            assertThat(claims[id]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(claims[id]?.reasonKey).isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        }
        assertThat(claims[backup]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun noMatchedProfileGivesNoSettingWriteAndNoBackup() {
        val claims = BridgeWriterControls.claims(facts(profile = ControlProfileFacts.NONE))

        assertThat(claims[nvWrite]?.reasonKey).isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        assertThat(claims[backup]?.reasonKey).isEqualTo(ControlReasons.PROFILE_NO_ENTRY)
        assertThat(claims[diagMask]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun withoutDiagOnlyTheLogMaskIsUnavailable() {
        val claims = BridgeWriterControls.claims(facts(bridge = BridgeAvailabilityState.NO_DIAG))

        assertThat(claims[diagMask]?.reasonKey).isEqualTo(ControlReasons.NO_DIAG)
        assertThat(claims[nvWrite]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(claims[backup]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun noProfileFactsComeFromAMissingProfile() {
        assertThat(ControlProfileFacts.of(null)).isEqualTo(ControlProfileFacts.NONE)
    }

    // Restart and ports

    @Test
    fun theModemRestartNeedsRootOnly() {
        assertThat(ModemRestartControls.claims(facts(bridge = BridgeAvailabilityState.DOWN))[modemRestart])
            .isEqualTo(ControlClaims.AVAILABLE)
        assertThat(ModemRestartControls.claims(facts(root = false))[modemRestart]).isEqualTo(ControlClaims.NEEDS_ROOT)
    }

    @Test
    fun aPortThatTheAppDoesNotBindIsNotProvided() {
        val port = PortControls("root_port", setOf(rootCap), bound = false, needs = PortControls.Needs.ROOT)

        assertThat(port.claims(facts())[rootCap]).isEqualTo(ControlClaims.NOT_PROVIDED)
        assertThat(port.claims(facts())[rootCap]?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
    }

    @Test
    fun theOemFiveGModeControlIsAvailableOnlyWhenTheServiceAnswers() {
        val n1 = CapabilityId("ctl.n1.mode")

        assertThat(OemSaModeControls.claims(facts(root = false).copy(oemSaModeAnswers = true))[n1])
            .isEqualTo(ControlClaims.NEEDS_ROOT)
        assertThat(OemSaModeControls.claims(facts().copy(oemSaModeAnswers = null))[n1]?.status)
            .isEqualTo(AvailabilityStatus.UNVERIFIED)
        assertThat(OemSaModeControls.claims(facts().copy(oemSaModeAnswers = false))[n1])
            .isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(OemSaModeControls.claims(facts().copy(oemSaModeAnswers = true))[n1])
            .isEqualTo(ControlClaims.AVAILABLE)
        assertThat(RootBinderControls.capabilities).doesNotContain(n1)
        assertThat(CapabilityCatalog.contains(n1)).isTrue()
    }

    @Test
    fun theBandPreferenceIsAvailableOnlyWhenTheSelectionChannelsAnswer() {
        val band = CapabilityId("ctl.band.preference")

        assertThat(SelectionChannelControls.claims(facts(root = false).copy(selectionChannelsAnswer = true))[band])
            .isEqualTo(ControlClaims.NEEDS_ROOT)
        assertThat(SelectionChannelControls.claims(facts().copy(selectionChannelsAnswer = null))[band]?.status)
            .isEqualTo(AvailabilityStatus.UNVERIFIED)
        assertThat(SelectionChannelControls.claims(facts().copy(selectionChannelsAnswer = false))[band])
            .isEqualTo(ControlClaims.PROBE_FAILED)
        assertThat(SelectionChannelControls.claims(facts().copy(selectionChannelsAnswer = true))[band])
            .isEqualTo(ControlClaims.AVAILABLE)
        assertThat(CapabilityCatalog.contains(band)).isTrue()
    }

    @Test
    fun aBrokenSelectionMethodMakesTheBandPreferenceFail() {
        val band = CapabilityId("ctl.band.preference")

        for (method in listOf(RootBinderRequest.SELECTION_GETTER, RootBinderRequest.SELECTION_SETTER)) {
            val claims = SelectionChannelControls.claims(
                facts(broken = setOf(method)).copy(selectionChannelsAnswer = true),
            )
            assertThat(claims[band]).isEqualTo(ControlClaims.PROBE_FAILED)
        }
    }

    @Test
    fun aBoundPortFollowsWhatItNeeds() {
        val rootPort = PortControls("root_port", setOf(rootCap), bound = true, needs = PortControls.Needs.ROOT)
        val hookPort = PortControls("wap", setOf(hookExample), bound = true, needs = PortControls.Needs.HOOK)

        assertThat(rootPort.claims(facts())[rootCap]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(rootPort.claims(facts(root = false))[rootCap]).isEqualTo(ControlClaims.NEEDS_ROOT)
        assertThat(hookPort.claims(facts(hook = false))[hookExample]).isEqualTo(ControlClaims.NEEDS_HOOK)
        assertThat(hookPort.claims(facts(hook = true))[hookExample]).isEqualTo(ControlClaims.AVAILABLE)
    }

    @Test
    fun everyMechanismClaimsOnlyCatalogControls() {
        val all = listOf(RootBinderControls, BridgeWriterControls, ModemRestartControls, NvLocationControls)
            .flatMap { it.capabilities }
        for (id in all) {
            assertThat(CapabilityCatalog.contains(id)).isTrue()
            assertThat(id.kind).isEqualTo(CapabilityKind.CTL)
        }
        assertThat(all.toSet()).hasSize(all.size)
    }

    // Runner and registry

    @Test
    fun theInputHoldsOnlyTheMechanismCapabilitiesAndAThrowFailsThemAll() {
        val stray = object : ControlMechanism {
            override val id = "stray"
            override val capabilities = setOf(rootCap)
            override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> =
                mapOf(rootCap to ControlClaims.AVAILABLE, firewall to ControlClaims.AVAILABLE)
        }
        val thrower = object : ControlMechanism {
            override val id = "thrower"
            override val capabilities = setOf(rootCap)
            override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> = error("boom")
        }

        val input = ControlCapabilityRunner.inputFor(stray, facts(), setOf(rootCap, firewall))
        assertThat(input.claims.keys).containsExactly(rootCap)
        assertThat(input.meta.provides).containsExactly(rootCap)
        assertThat(input.kind).isEqualTo(ProviderKind.BACKEND)
        assertThat(ControlCapabilityRunner.inputFor(thrower, facts(), setOf(rootCap)).claims)
            .containsExactly(rootCap, ControlClaims.PROBE_FAILED)
    }

    @Test
    fun aPresentMechanismThatNoActionNeedsIsNeverUsable() {
        val claims = ControlCapabilityRunner.inputFor(RootBinderControls, facts(), setOf(disable2g)).claims

        assertThat(claims[disable2g]).isEqualTo(ControlClaims.AVAILABLE)
        assertThat(claims[disable3g]).isEqualTo(ControlClaims.NO_ACTION)
        assertThat(claims[cipher]).isEqualTo(ControlClaims.NO_ACTION)
        assertThat(ControlClaims.NO_ACTION.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
    }

    @Test
    fun theNeedsComeFromTheActionRegistrationsAndTheirFeaturesAndCountOnlyControls() {
        val block2g = TestAction("block_2g", requires = setOf(disable2g))
        val kill = TestAction("volte_vowifi_kill", requires = emptySet())
        val observer = TestAction("observer_only", requires = emptySet())
        val features = listOf(
            feature("volte_vowifi_kill", CapabilityRequirement(any = setOf(CapabilityId("ctl.ims.volte"), vowifi))),
            feature("observer_only", CapabilityRequirement(all = setOf(CapabilityId("obs.fw.cell")))),
            feature("telemetry_firewall", CapabilityRequirement(all = setOf(firewall))),
        )

        val needs = ControlCapabilityRunner.needsOf(listOf(block2g, kill, observer), features)

        // The firewall feature has no installed action, and obs.* is not a control.
        assertThat(needs).containsExactly(disable2g, CapabilityId("ctl.ims.volte"), vowifi)
    }

    /** Every capability of the three mechanisms except block 3G, as installed actions would need. */
    private val neededByActions: Set<CapabilityId> =
        (RootBinderControls.capabilities + BridgeWriterControls.capabilities + ModemRestartControls.capabilities) - disable3g

    @Test
    fun theRunnerSetsTheProfileAndFollowsTheFactsInTheRegistry() = runTest {
        val registry = CapabilityRegistry()
        registry.setInstallState(InstallState(level = InstallLevel.L1, hookLoaded = false))
        val current = MutableStateFlow(facts(bridge = BridgeAvailabilityState.CONNECTING))
        val runner = ControlCapabilityRunner(
            mechanisms = listOf(RootBinderControls, BridgeWriterControls, ModemRestartControls),
            registry = registry,
            facts = current,
            profile = { ProfileInput(profileId = "test-profile") },
            actionNeeds = { neededByActions },
            scope = backgroundScope,
        )

        assertThat(runner.start()).isTrue()
        assertThat(runner.start()).isFalse()
        runCurrent()

        assertThat(runner.needs).isEqualTo(neededByActions)
        assertThat(registry.inputs.profile?.profileId).isEqualTo("test-profile")
        assertThat(registry[disable2g]?.isUsable).isTrue()
        assertThat(registry[modemRestart]?.isUsable).isTrue()
        assertThat(registry[nvWrite]?.isUsable).isFalse()
        assertThat(registry[firewall]?.isUsable).isFalse()
        assertThat(registry[firewall]?.availability?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
        // No installed action needs block 3G, so its switch is not offered.
        assertThat(registry[disable3g]?.isUsable).isFalse()
        assertThat(registry[disable3g]?.availability?.reasonKey).isEqualTo(ControlReasons.NO_ACTION)
        // The catalog keeps its install levels: the null cipher control uses the root binder, so
        // root alone (L1) makes it available, without the boot module.
        assertThat(registry[cipher]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)

        current.value = facts()
        runCurrent()
        assertThat(registry[nvWrite]?.isUsable).isTrue()
        assertThat(registry[backup]?.isUsable).isTrue()

        current.value = facts(root = false, bridge = BridgeAvailabilityState.NO_ROOT)
        runCurrent()
        assertThat(registry[disable2g]?.isUsable).isFalse()
        assertThat(registry[nvWrite]?.isUsable).isFalse()
    }

    @Test
    fun aProfileThatCannotBeReadSetsNoProfileAndTheClaimsStillArrive() = runTest {
        val registry = CapabilityRegistry()
        registry.setInstallState(InstallState(level = InstallLevel.L1, hookLoaded = false))
        val runner = ControlCapabilityRunner(
            mechanisms = listOf(RootBinderControls),
            registry = registry,
            facts = MutableStateFlow(facts()),
            profile = { error("bad signature") },
            actionNeeds = { setOf(disable2g) },
            scope = backgroundScope,
        )

        runner.start()
        runCurrent()

        assertThat(registry.inputs.profile).isNull()
        assertThat(registry[disable2g]?.isUsable).isTrue()
    }

    @Test
    fun actionNeedsThatCannotBeReadOfferNoControl() = runTest {
        val registry = CapabilityRegistry()
        registry.setInstallState(InstallState(level = InstallLevel.L1, hookLoaded = false))
        val runner = ControlCapabilityRunner(
            mechanisms = listOf(RootBinderControls),
            registry = registry,
            facts = MutableStateFlow(facts()),
            profile = { null },
            actionNeeds = { error("catalogue missing") },
            scope = backgroundScope,
        )

        runner.start()
        runCurrent()

        assertThat(runner.needs).isEmpty()
        assertThat(registry[disable2g]?.isUsable).isFalse()
        assertThat(registry[disable2g]?.availability?.reasonKey).isEqualTo(ControlReasons.NO_ACTION)
    }

    @Test
    fun theProtectShieldsFollowTheRegistryWhenTheMechanismsArrive() = runTest {
        val registry = CapabilityRegistry()
        registry.setInstallState(InstallState(level = InstallLevel.L1, hookLoaded = false))
        val features = listOf(
            feature("block_2g", CapabilityRequirement(all = setOf(disable2g))),
            feature("telemetry_firewall", CapabilityRequirement(all = setOf(firewall))),
        )
        val current = MutableStateFlow(facts(root = false, bridge = BridgeAvailabilityState.NO_ROOT))
        val runner = ControlCapabilityRunner(
            mechanisms = listOf(RootBinderControls),
            registry = registry,
            facts = current,
            profile = { null },
            actionNeeds = { ControlCapabilityRunner.needsOf(listOf(TestAction("block_2g", setOf(disable2g))), features) },
            scope = backgroundScope,
        )
        runner.start()
        runCurrent()

        val before = RegistryProtectionStateReader.shields(features, registry.availability.value, emptyList())
        current.value = facts()
        runCurrent()
        val after = RegistryProtectionStateReader.shields(features, registry.availability.value, emptyList())

        assertThat(before.map { it.available }).containsExactly(false, false).inOrder()
        assertThat(after.map { it.available }).containsExactly(true, false).inOrder()
    }

    private fun feature(id: String, requires: CapabilityRequirement) = FeatureDescriptor(
        id = id,
        kind = FeatureKind.ENFORCEMENT,
        category = FeatureCategory.NET_TYPE_CIPHER_POLICY,
        title = StringRef("@string/control_test_title"),
        summary = StringRef("@string/control_test_summary"),
        requires = requires,
        minInstallLevel = InstallLevel.L1,
        status = FeatureStatus.PROVEN,
        perSim = true,
        cost = Cost(StringRef("@string/control_test_cost"), CostImpact.COVERAGE_LOSS),
        revert = Revert(RevertType.AUTOMATIC, StringRef("@string/control_test_revert")),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = true, group = ShieldGroup.COMMON, order = 0),
        actionIds = listOf(id),
    )

    /** An action that only states its feature and its registration. Its steps are never called. */
    private class TestAction(override val featureId: String, requires: Set<CapabilityId>) : ActionPlugin {
        override val meta: PluginMeta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, requires, emptySet())
        override val signallingCost: Boolean = false

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(meta.id)

        override suspend fun observe(target: Target): ActualState = ActualState.unknown(target)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = PlanOutcome.Unknown

        override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Unsupported

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = ApplyResult.Unsupported

        override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.Unknown("test")

        override suspend fun revert(record: JournalRecord): RevertResult = RevertResult.Unsupported
    }
}
