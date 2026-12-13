package dev.nightjar.mast.policy.shields

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCapabilityRegistry
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.MergeLayer
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.Resolution
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.PresetCondition
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.io.IOException

class ShieldServiceTest {

    private val presets: PresetSet = run {
        fun text(level: String) = File("src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val radio = CapabilityId("ctl.radio.power")

    private class MemoryPersistence(
        var stored: OverrideMap = emptyMap(),
        var fail: Boolean = false,
    ) : OverridePersistence {
        override suspend fun load(): OverrideMap = stored

        override suspend fun save(overrides: OverrideMap) {
            if (fail) throw IOException("disk full")
            stored = overrides
        }
    }

    private fun descriptor(
        id: String,
        group: ShieldGroup = ShieldGroup.COMMON,
        order: Int = 0,
        visible: Boolean = true,
        perSim: Boolean = true,
        level: InstallLevel = InstallLevel.L1,
        status: FeatureStatus = FeatureStatus.PROVEN,
    ) = FeatureDescriptor(
        id = id,
        kind = FeatureKind.ENFORCEMENT,
        category = FeatureCategory.NET_TYPE_CIPHER_POLICY,
        title = StringRef("@string/policy_test_title"),
        summary = StringRef("@string/policy_test_summary"),
        requires = CapabilityRequirement(all = setOf(radio)),
        minInstallLevel = level,
        status = status,
        perSim = perSim,
        cost = Cost(StringRef("@string/policy_test_cost"), CostImpact.COVERAGE_LOSS),
        revert = Revert(RevertType.AUTOMATIC, StringRef("@string/policy_test_revert")),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = visible, group = group, order = order),
        actionIds = listOf("${id}_action"),
    )

    private class Setup(
        val service: ShieldService,
        val store: ShieldOverrideStore,
        val registry: FakeCapabilityRegistry,
        val persistence: MemoryPersistence,
    )

    private fun setup(
        descriptors: List<FeatureDescriptor>,
        status: AvailabilityStatus? = AvailabilityStatus.AVAILABLE,
        levels: Set<InstallLevel> = InstallLevel.entries.toSet(),
        persistence: MemoryPersistence = MemoryPersistence(),
    ): Setup {
        val registry = FakeCapabilityRegistry()
        if (status != null) {
            registry.set(radio, Availability(status, "capability_reason_radio", null, AvailabilityConfidence.PROBED))
        }
        registry.setInstallLevels(levels)
        val store = ShieldOverrideStore(persistence)
        val source = object : FeatureDescriptorSource {
            override suspend fun descriptors(): List<FeatureDescriptor> = descriptors
        }
        return Setup(ShieldService(source, registry, store), store, registry, persistence)
    }

    private fun inputs(
        sim: SimSlot,
        level: Level,
        overrides: Map<String, FeatureValue>,
        lockdown: Boolean = false,
    ): MergeInputs {
        val capabilities = Level.entries.flatMap { l ->
            presets.forLevel(l).entries.flatMap { e ->
                e.capabilities + e.conditions.filterIsInstance<PresetCondition.Capability>().map { it.id }
            }
        }.toSet()
        return MergeInputs(
            sim = sim,
            level = level,
            lockdownActive = lockdown,
            overrides = overrides,
            availability = capabilities.associateWith { AvailabilityStatus.AVAILABLE },
            installLevels = InstallLevel.entries.toSet(),
            nowMs = 1_700_000_000_000L,
        )
    }

    @Test
    fun `an override is stored for one SIM only`() = runTest {
        val s = setup(listOf(descriptor("block_3g")))
        val result = s.service.setShield(sim0, "block_3g", FeatureValue.On)
        assertThat(result).isEqualTo(OverrideResult.Stored(sim0, persisted = true))
        assertThat(s.store.forSim(sim0)).containsExactly("block_3g", FeatureValue.On)
        assertThat(s.store.forSim(sim1)).isEmpty()
        assertThat(s.persistence.stored).isEqualTo(mapOf(sim0 to mapOf("block_3g" to FeatureValue.On)))

        val one = PolicyMerge.merge(presets, inputs(sim0, Level.GUARD, s.store.forSim(sim0))).associateBy { it.key }
        val two = PolicyMerge.merge(presets, inputs(sim1, Level.GUARD, s.store.forSim(sim1))).associateBy { it.key }
        assertThat(one.getValue("block_3g").layer).isEqualTo(MergeLayer.OVERRIDE)
        assertThat(one.getValue("block_3g").resolution).isEqualTo(Resolution.Value(FeatureValue.On))
        assertThat(two.getValue("block_3g").layer).isEqualTo(MergeLayer.PRESET)
    }

    @Test
    fun `an override survives a level change, shows as custom and reset removes it`() = runTest {
        val s = setup(listOf(descriptor("block_3g"), descriptor("block_2g", order = 1)))
        s.service.setShield(sim0, "block_3g", FeatureValue.On)
        s.service.setShield(sim1, "block_2g", FeatureValue.Off)

        val watch = s.service.shields(sim0, Level.WATCH, presets)
        val item = watch.protect.single { it.descriptor.id == "block_3g" }
        assertThat(item.override).isEqualTo(FeatureValue.On)
        assertThat(item.levelValue).isEqualTo(FeatureValue.Off)
        assertThat(item.custom).isTrue()
        assertThat(watch.hasCustom).isTrue()
        assertThat(watch.protect.single { it.descriptor.id == "block_2g" }.custom).isFalse()

        assertThat(s.service.resetToLevel(sim0)).isTrue()
        assertThat(s.store.forSim(sim0)).isEmpty()
        assertThat(s.store.forSim(sim1)).containsExactly("block_2g", FeatureValue.Off)
        assertThat(s.service.shields(sim0, Level.WATCH, presets).hasCustom).isFalse()
    }

    @Test
    fun `a missing install level is no absence on this phone, an unavailable capability is`() = runTest {
        // The coarse mode leaves out an absent member only. A member that waits for an install level stays a part.
        val needsBoot = setup(listOf(descriptor("supl_xtra_control", level = InstallLevel.L2)), levels = setOf(InstallLevel.L1))
        assertThat(needsBoot.service.isAbsentOnThisPhone("supl_xtra_control")).isFalse()

        val absent = setup(listOf(descriptor("lpp_gating")), status = AvailabilityStatus.UNAVAILABLE)
        assertThat(absent.service.isAbsentOnThisPhone("lpp_gating")).isTrue()
    }

    @Test
    fun `an override equal to the level value is not custom`() = runTest {
        val s = setup(listOf(descriptor("block_2g")))
        s.service.setShield(sim0, "block_2g", FeatureValue.On)
        val guard = s.service.shields(sim0, Level.GUARD, presets).protect.single()
        assertThat(guard.levelValue).isEqualTo(FeatureValue.On)
        assertThat(guard.custom).isFalse()
    }

    @Test
    fun `the list has the six common shields first and every other visible shield under modem hardening`() = runTest {
        val common = (1..7).map { descriptor("common_$it", order = 10 - it) }
        val hardening = listOf(
            descriptor("nv_b", ShieldGroup.MODEM_HARDENING, order = 2),
            descriptor("nv_a", ShieldGroup.MODEM_HARDENING, order = 2),
            descriptor("nv_c", ShieldGroup.MODEM_HARDENING, order = 1),
        )
        val hidden = descriptor("hidden", visible = false)
        val s = setup(common + hardening + hidden)
        val list = s.service.shields(sim0, Level.GUARD, presets)
        assertThat(list.protect.map { it.descriptor.id })
            .containsExactly("common_7", "common_6", "common_5", "common_4", "common_3", "common_2").inOrder()
        assertThat(list.modemHardening.map { it.descriptor.id })
            .containsExactly("common_1", "nv_c", "nv_a", "nv_b").inOrder()
        val first = list.protect.first()
        assertThat(first.descriptor.cost.impact).isEqualTo(CostImpact.COVERAGE_LOSS)
        assertThat(first.descriptor.revert.type).isEqualTo(RevertType.AUTOMATIC)
        assertThat(first.availability).isEqualTo(FeatureAvailability.Available())
    }

    @Test
    fun `turning on a feature that cannot work returns the reason and stores nothing`() = runTest {
        val unavailable = setup(listOf(descriptor("block_3g")), status = AvailabilityStatus.UNAVAILABLE)
        assertThat(unavailable.service.setShield(sim0, "block_3g", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused("capability_reason_radio"))
        assertThat(unavailable.store.forSim(sim0)).isEmpty()
        assertThat(unavailable.persistence.stored).isEmpty()
        // Off and removal stay allowed.
        assertThat(unavailable.service.setShield(sim0, "block_3g", FeatureValue.Off))
            .isEqualTo(OverrideResult.Stored(sim0, persisted = true))

        val unknown = setup(listOf(descriptor("block_3g")), status = null)
        assertThat(unknown.service.setShield(sim0, "block_3g", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused(ShieldReasons.AVAILABILITY_UNKNOWN))

        val level = setup(listOf(descriptor("block_3g", level = InstallLevel.L3)), levels = setOf(InstallLevel.L1))
        assertThat(level.service.setShield(sim0, "block_3g", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused(ShieldReasons.INSTALL_LEVEL))

        val design = setup(listOf(descriptor("block_3g", status = FeatureStatus.DESIGN)))
        assertThat(design.service.setShield(sim0, "block_3g", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused(ShieldReasons.NOT_READY))

        val s = setup(listOf(descriptor("block_3g")))
        assertThat(s.service.setShield(sim0, "no_such_feature", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused(ShieldReasons.UNKNOWN_FEATURE))
        assertThat(s.service.setShield(sim0, "Not A Key", FeatureValue.On))
            .isEqualTo(OverrideResult.Refused(ShieldReasons.UNKNOWN_FEATURE))
    }

    @Test
    fun `an active Lockdown wins over an override until it ends`() = runTest {
        val s = setup(listOf(descriptor("block_3g")))
        s.service.setShield(sim0, "block_3g", FeatureValue.Off)
        val overrides = s.store.forSim(sim0)
        val during = PolicyMerge.merge(presets, inputs(sim0, Level.GUARD, overrides, lockdown = true))
            .associateBy { it.key }
        assertThat(during.getValue("block_3g").layer).isEqualTo(MergeLayer.LOCKDOWN)
        val after = PolicyMerge.merge(presets, inputs(sim0, Level.GUARD, overrides)).associateBy { it.key }
        assertThat(after.getValue("block_3g").layer).isEqualTo(MergeLayer.OVERRIDE)
        assertThat(after.getValue("block_3g").resolution).isEqualTo(Resolution.Value(FeatureValue.Off))

        val item = s.service.shields(sim0, Level.GUARD, presets, lockdownActive = true).protect.single()
        assertThat(item.overriddenByLockdown).isTrue()
    }

    @Test
    fun `a feature that is not per SIM keeps its override on the device-wide slot`() = runTest {
        val s = setup(listOf(descriptor("telemetry_firewall", perSim = false)))
        assertThat(s.service.setShield(sim1, "telemetry_firewall", FeatureValue.On))
            .isEqualTo(OverrideResult.Stored(SimSlot.DEVICE, persisted = true))
        assertThat(s.store.forSim(SimSlot.DEVICE)).containsExactly("telemetry_firewall", FeatureValue.On)
        assertThat(s.service.shields(sim0, Level.WATCH, presets).protect.single().override).isEqualTo(FeatureValue.On)
    }

    @Test
    fun `setting a whole-phone feature removes its leftover SIM overrides`() = runTest {
        val s = setup(listOf(descriptor("telemetry_firewall", perSim = false)))
        s.store.set(sim0, "telemetry_firewall", FeatureValue.Off)
        s.store.set(sim1, "telemetry_firewall", FeatureValue.Off)
        assertThat(s.service.setShield(sim0, "telemetry_firewall", FeatureValue.On))
            .isEqualTo(OverrideResult.Stored(SimSlot.DEVICE, persisted = true))
        assertThat(s.store.forSim(SimSlot.DEVICE)).containsExactly("telemetry_firewall", FeatureValue.On)
        assertThat(s.store.forSim(sim0)).doesNotContainKey("telemetry_firewall")
        assertThat(s.store.forSim(sim1)).doesNotContainKey("telemetry_firewall")
    }

    @Test
    fun `stored overrides load once and a store failure keeps the change in force`() = runTest {
        val persistence = MemoryPersistence(stored = mapOf(sim0 to mapOf("block_2g" to FeatureValue.Off)))
        val s = setup(listOf(descriptor("block_2g"), descriptor("block_3g")), persistence = persistence)
        persistence.fail = true
        assertThat(s.service.setShield(sim0, "block_3g", FeatureValue.On))
            .isEqualTo(OverrideResult.Stored(sim0, persisted = false))
        assertThat(s.store.forSim(sim0)).containsExactly("block_2g", FeatureValue.Off, "block_3g", FeatureValue.On)
        persistence.fail = false
        assertThat(s.service.setShield(sim0, "block_3g", null)).isEqualTo(OverrideResult.Stored(sim0, persisted = true))
        assertThat(persistence.stored).isEqualTo(mapOf(sim0 to mapOf("block_2g" to FeatureValue.Off)))
    }
}
