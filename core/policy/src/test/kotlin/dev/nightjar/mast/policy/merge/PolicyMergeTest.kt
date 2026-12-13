package dev.nightjar.mast.policy.merge

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.OverlayEnd
import dev.nightjar.mast.policy.model.PresetCondition
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import java.io.File
import org.junit.Test

class PolicyMergeTest {

    private val presets: PresetSet = run {
        fun text(level: String) = File("src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val now = 1_700_000_000_000L

    /** Every capability that a preset entry needs or that a condition names. */
    private val allCapabilities: Set<CapabilityId> = Level.entries.flatMap { level ->
        presets.forLevel(level).entries.flatMap { e ->
            e.capabilities + e.conditions.filterIsInstance<PresetCondition.Capability>().map { it.id }
        }
    }.toSet()

    private val allProofs = setOf(
        "avoid_suspect_cell.mechanism_proven",
        "cs_fallback.present",
    )

    private fun inputs(
        level: Level = Level.GUARD,
        sim: SimSlot = sim0,
        capabilities: AvailabilityStatus? = AvailabilityStatus.AVAILABLE,
        proofs: Set<String> = emptySet(),
    ) = MergeInputs(
        sim = sim,
        level = level,
        availability = if (capabilities == null) emptyMap() else allCapabilities.associateWith { capabilities },
        installLevels = InstallLevel.entries.toSet(),
        proofs = proofs,
        nowMs = now,
    )

    private fun wires(features: List<ResolvedFeature>): Map<String, String> = features.associate { it.key to it.resolution.wire }

    // ----- The level table, row by row.

    @Test
    fun aFreshSimResolvesToTheGuardColumn() {
        val out = PolicyMerge.merge(presets, inputs())

        assertThat(wires(out)).containsExactlyEntriesIn(GUARD_COLUMN)
        assertThat(out.map { it.layer }.toSet()).containsExactly(MergeLayer.PRESET)
    }

    @Test
    fun watchAndLockdownResolveToTheirColumnsWithUnmetConditions() {
        assertThat(wires(PolicyMerge.merge(presets, inputs(Level.WATCH)))).containsExactlyEntriesIn(WATCH_COLUMN)
        assertThat(wires(PolicyMerge.merge(presets, inputs(Level.LOCKDOWN)))).containsExactlyEntriesIn(LOCKDOWN_COLUMN)
    }

    @Test
    fun lockdownBlocksNetworkLocationRequestsWithNoProofFlag() {
        val lockdown = PolicyMerge.merge(presets, inputs(Level.LOCKDOWN))
        assertThat(wires(lockdown)["lpp_gating"]).isEqualTo("on")
        assertThat(presets.forLevel(Level.LOCKDOWN).entry("lpp_gating")?.conditions).isEmpty()
        assertThat(
            Level.entries.flatMap { level -> presets.forLevel(level).entries }
                .flatMap { it.conditions }
                .filterIsInstance<PresetCondition.Proof>()
                .map { it.key }
                .filter { it.startsWith("lpp_gating.") },
        ).isEmpty()
    }

    @Test
    fun conditionalCellsTurnOnOnlyWithTheirProofOrCapability() {
        val proven = wires(PolicyMerge.merge(presets, inputs(Level.LOCKDOWN, proofs = allProofs)))
        assertThat(proven["unknown_towers"]).isEqualTo("on")
        assertThat(proven["volte_vowifi_kill"]).isEqualTo("mode:vowifi_off_volte_off")

        // Unknown towers need the proof of the tower avoid mechanism. Another proof is not enough.
        val avoidProof = wires(PolicyMerge.merge(presets, inputs(Level.LOCKDOWN, proofs = setOf("avoid_suspect_cell.mechanism_proven"))))
        assertThat(avoidProof["unknown_towers"]).isEqualTo("on")
        val otherProof = wires(PolicyMerge.merge(presets, inputs(Level.LOCKDOWN, proofs = setOf("cs_fallback.present"))))
        assertThat(otherProof["unknown_towers"]).isEqualTo("off")

        // "All" match: the CS fallback proof without the VoLTE capability is not enough.
        val noVolte = inputs(Level.LOCKDOWN, proofs = allProofs).let {
            it.copy(availability = it.availability + (CapabilityId("ctl.ims.volte") to AvailabilityStatus.UNAVAILABLE))
        }
        assertThat(wires(PolicyMerge.merge(presets, noVolte))["volte_vowifi_kill"]).isEqualTo("mode:vowifi_off")

        // Guard: N1 mode needs a SUCI profile on the SIM.
        val noSuci = inputs().let {
            it.copy(availability = it.availability + (CapabilityId("obs.sim.suci_profile") to AvailabilityStatus.UNVERIFIED))
        }
        assertThat(wires(PolicyMerge.merge(presets, noSuci))["sa_n1_mode"]).isEqualTo("off")
    }

    // ----- Three levels x capability on/off.

    @Test
    fun everyLevelAndCapabilityCombination() {
        val columns = mapOf(Level.WATCH to WATCH_COLUMN, Level.GUARD to GUARD_COLUMN, Level.LOCKDOWN to LOCKDOWN_COLUMN)
        for (level in Level.entries) {
            for (capabilitiesOn in listOf(true, false)) {
                val status = if (capabilitiesOn) AvailabilityStatus.AVAILABLE else AvailabilityStatus.UNAVAILABLE
                val out = PolicyMerge.merge(presets, inputs(level, capabilities = status))
                val case = "$level capabilities=$capabilitiesOn"
                assertWithMessage(case).that(out.map { it.key }).isEqualTo(presets.keys)
                for (feature in out) {
                    val entry = presets.forLevel(level).entry(feature.key)!!
                    val expected = when {
                        !capabilitiesOn && entry.capabilities.isNotEmpty() ->
                            "unavailable:${entry.capabilities.minByOrNull { it.value }!!.value}:unavailable"
                        else -> columns.getValue(level).getValue(feature.key)
                    }
                    assertWithMessage("$case ${feature.key}").that(feature.resolution.wire).isEqualTo(expected)
                }
            }
        }
    }

    // ----- Safety constraints.

    @Test
    fun aMissingCapabilityGivesUnavailableAndNoPlan() {
        val out = PolicyMerge.merge(
            presets,
            inputs().let { it.copy(availability = it.availability - CapabilityId("ctl.backup.partitions")) },
        ).single { it.key == "qcom_fake_bts_barring" }

        assertThat(out.resolution).isEqualTo(Resolution.Unavailable("ctl.backup.partitions:unknown"))
        assertThat(out.resolution.producesPlan).isFalse()
        assertThat(out.layer).isEqualTo(MergeLayer.SAFETY)
    }

    @Test
    fun beforeTheRegistryKnowsAnythingEveryFeatureWithACapabilityIsUnavailable() {
        val out = PolicyMerge.merge(presets, inputs(capabilities = null))

        for (feature in out) {
            val needs = presets.guard.entry(feature.key)!!.capabilities.isNotEmpty()
            assertWithMessage(feature.key).that(feature.resolution.producesPlan).isEqualTo(!needs)
        }
    }

    @Test
    fun aMissingInstallLevelOrASafetyHoldGivesUnavailable() {
        val noLevel = inputs().copy(installLevels = emptySet())
        assertThat(wires(PolicyMerge.merge(presets, noLevel))["block_3g"]).isEqualTo("unavailable:install_level:L1")

        val held = inputs().copy(safetyHolds = mapOf("block_2g" to "no_backup"))
        assertThat(wires(PolicyMerge.merge(presets, held))["block_2g"]).isEqualTo("unavailable:hold:no_backup")
    }

    @Test
    fun safetyOutranksLockdownOverridesAndOverlays() {
        val base = inputs().let { it.copy(availability = it.availability + (CapabilityId("ctl.net_type.disable_3g") to AvailabilityStatus.NEEDS_INSTALL)) }
        val all = base.copy(
            lockdownActive = true,
            overrides = mapOf("block_3g" to FeatureValue.On),
            overlays = listOf(overlay("o1", mapOf("block_3g" to FeatureValue.On))),
        )

        val out = PolicyMerge.merge(presets, all).single { it.key == "block_3g" }

        assertThat(out.resolution).isEqualTo(Resolution.Unavailable("ctl.net_type.disable_3g:needs_install"))
    }

    @Test
    fun aUserOffOfAnUnavailableFeatureIsOffSoAnEarlierChangeGoesBack() {
        // An update dropped the feature for this phone while a change of it is applied. Before the fix the user's
        // Off resolved to unavailable, the reconciler skipped it, and the applied change stayed.
        val base = inputs().let { it.copy(availability = it.availability + (CapabilityId("ctl.net_type.disable_3g") to AvailabilityStatus.UNAVAILABLE)) }

        val off = PolicyMerge.merge(presets, base.copy(overrides = mapOf("block_3g" to FeatureValue.Off))).single { it.key == "block_3g" }
        val on = PolicyMerge.merge(presets, base.copy(overrides = mapOf("block_3g" to FeatureValue.On))).single { it.key == "block_3g" }
        val lockdown = PolicyMerge.merge(presets, base.copy(lockdownActive = true, overrides = mapOf("block_3g" to FeatureValue.Off)))
            .single { it.key == "block_3g" }

        assertThat(off.resolution).isEqualTo(Resolution.Value(FeatureValue.Off))
        assertThat(off.layer).isEqualTo(MergeLayer.OVERRIDE)
        assertThat(on.resolution).isEqualTo(Resolution.Unavailable("ctl.net_type.disable_3g:unavailable"))
        assertThat(lockdown.resolution).isInstanceOf(Resolution.Unavailable::class.java)
    }

    @Test
    fun degradedCapabilitiesStillWork() {
        val out = PolicyMerge.merge(presets, inputs(capabilities = AvailabilityStatus.DEGRADED))

        assertThat(wires(out)).containsExactlyEntriesIn(GUARD_COLUMN)
    }

    // ----- Priority of lockdown, overrides, overlays and preset.

    @Test
    fun anActiveLockdownOutranksOverridesAndOverlays() {
        val out = PolicyMerge.merge(
            presets,
            inputs().copy(
                lockdownActive = true,
                overrides = mapOf("block_3g" to FeatureValue.Off),
                overlays = listOf(overlay("o1", mapOf("telemetry_firewall" to FeatureValue.Off))),
            ),
        )

        assertThat(wires(out)).containsExactlyEntriesIn(LOCKDOWN_COLUMN)
        assertThat(out.map { it.layer }.toSet()).containsExactly(MergeLayer.LOCKDOWN)
    }

    @Test
    fun anOverrideOutranksAnOverlayAndTheOverlayOutranksThePreset() {
        val out = PolicyMerge.merge(
            presets,
            inputs().copy(
                overrides = mapOf("block_3g" to FeatureValue.On),
                overlays = listOf(overlay("o1", mapOf("block_3g" to FeatureValue.Off, "radio_kill_switch" to FeatureValue.On))),
            ),
        ).associateBy { it.key }

        assertThat(out.getValue("block_3g").layer).isEqualTo(MergeLayer.OVERRIDE)
        assertThat(out.getValue("block_3g").resolution.wire).isEqualTo("on")
        assertThat(out.getValue("radio_kill_switch").source).isEqualTo("overlay:o1")
        assertThat(out.getValue("radio_kill_switch").resolution.wire).isEqualTo("on")
        assertThat(out.getValue("block_2g").layer).isEqualTo(MergeLayer.PRESET)
    }

    @Test
    fun onlyActiveOverlaysForThisSimApplyAndTheNewestWins() {
        val overlays = listOf(
            overlay("old", mapOf("block_3g" to FeatureValue.On), startMs = now - 2_000),
            overlay("new", mapOf("block_3g" to FeatureValue.Suggest), startMs = now - 1_000),
            overlay("ended", mapOf("telemetry_firewall" to FeatureValue.On), end = OverlayEnd.At(now)),
            overlay("future", mapOf("radio_kill_switch" to FeatureValue.On), startMs = now + 1),
            overlay("other-sim", mapOf("lpp_gating" to FeatureValue.On), sim = sim1),
        )

        val out = wires(PolicyMerge.merge(presets, inputs().copy(overlays = overlays)))

        assertThat(out["block_3g"]).isEqualTo("suggest")
        assertThat(out["telemetry_firewall"]).isEqualTo("off")
        assertThat(out["radio_kill_switch"]).isEqualTo("off")
        assertThat(out["lpp_gating"]).isEqualTo("off")
    }

    // ----- Purity.

    @Test
    fun theSameInputsGiveByteIdenticalOutput() {
        val input = inputs(Level.LOCKDOWN, proofs = setOf("cs_fallback.present")).copy(
            overlays = listOf(overlay("b", mapOf("block_3g" to FeatureValue.On)), overlay("a", mapOf("block_3g" to FeatureValue.Off))),
        )
        // The same inputs with the maps and lists built in another order.
        val shuffled = input.copy(
            availability = input.availability.entries.reversed().associate { it.key to it.value },
            overlays = input.overlays.reversed(),
        )

        val first = PolicyMerge.encode(PolicyMerge.merge(presets, input)).toByteArray()
        val second = PolicyMerge.encode(PolicyMerge.merge(presets, shuffled)).toByteArray()

        assertThat(second).isEqualTo(first)
        assertThat(PolicyMerge.desired(presets, input)).isEqualTo(PolicyMerge.desired(presets, shuffled))
        assertThat(PolicyMerge.desired(presets, input).map { it.computedMs }.toSet()).containsExactly(now)
    }

    private fun overlay(
        id: String,
        values: Map<String, FeatureValue>,
        startMs: Long = now - 1_000,
        end: OverlayEnd = OverlayEnd.WhileTriggerActive,
        sim: SimSlot? = null,
    ) = Overlay(id, sourceTrigger = "likely_attack", sim = sim, startMs = startMs, end = end, values = values)

    private companion object {
        /** The Guard column of the level table, with every capability working. */
        val GUARD_COLUMN = mapOf(
            "validated_detectors" to "on",
            "block_2g" to "on",
            "block_3g" to "off",
            "require_encryption" to "on",
            "transparency_events" to "on",
            "qcom_fake_bts_barring" to "on",
            "disable_mdt" to "on",
            "lpp_gating" to "off",
            "supl_xtra_control" to "mode:strip_imsi",
            "sa_n1_mode" to "on",
            "avoid_suspect_cell" to "off",
            "unknown_towers" to "off",
            "volte_vowifi_kill" to "mode:vowifi_trusted_only",
            "telemetry_firewall" to "off",
            "radio_kill_switch" to "off",
            "call_forwarding_watchdog" to "interval_hours:6",
            "network_hint_policy" to "on",
            "disable_log_upload" to "off",
            "coarse_location" to "off",
            "legacy_positioning_knobs" to "off",
            "reject_backoff" to "off",
            "esim_change_confirm" to "on",
            "ignore_legacy_redirect" to "off",
            "forwarding_revert" to "suggest",
        )

        val WATCH_COLUMN = mapOf(
            "validated_detectors" to "on",
            "block_2g" to "off",
            "block_3g" to "off",
            "require_encryption" to "off",
            "transparency_events" to "on",
            "qcom_fake_bts_barring" to "off",
            "disable_mdt" to "off",
            "lpp_gating" to "off",
            "supl_xtra_control" to "off",
            "sa_n1_mode" to "off",
            "avoid_suspect_cell" to "suggest",
            "unknown_towers" to "off",
            "volte_vowifi_kill" to "off",
            "telemetry_firewall" to "off",
            "radio_kill_switch" to "off",
            "call_forwarding_watchdog" to "interval_hours:24",
            "network_hint_policy" to "off",
            "disable_log_upload" to "off",
            "coarse_location" to "off",
            "legacy_positioning_knobs" to "off",
            "reject_backoff" to "off",
            "esim_change_confirm" to "off",
            "ignore_legacy_redirect" to "off",
            "forwarding_revert" to "suggest",
        )

        /** The Lockdown column with no proof flag: the conditional cells use their unmet value. */
        val LOCKDOWN_COLUMN = mapOf(
            "validated_detectors" to "on",
            "block_2g" to "on",
            "block_3g" to "on",
            "require_encryption" to "on",
            "transparency_events" to "on",
            "qcom_fake_bts_barring" to "on",
            "disable_mdt" to "on",
            "lpp_gating" to "on",
            "supl_xtra_control" to "mode:off",
            "sa_n1_mode" to "on",
            "avoid_suspect_cell" to "off",
            "unknown_towers" to "off",
            "volte_vowifi_kill" to "mode:vowifi_off",
            "telemetry_firewall" to "on",
            "radio_kill_switch" to "auto:likely_attack",
            "call_forwarding_watchdog" to "interval_hours:1",
            "network_hint_policy" to "on",
            "disable_log_upload" to "on",
            "coarse_location" to "off",
            "legacy_positioning_knobs" to "off",
            "reject_backoff" to "off",
            "esim_change_confirm" to "on",
            "ignore_legacy_redirect" to "on",
            "forwarding_revert" to "suggest",
        )
    }
}
