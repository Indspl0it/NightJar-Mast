package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.wiring.enforcement.CoarseLocationWiringModule
import dev.nightjar.mast.app.wiring.enforcement.NvWriteWiringModule
import dev.nightjar.mast.app.wiring.firewall.TelemetryFirewallWiringModule
import dev.nightjar.mast.app.wiring.nettype.NetworkHintWiringModule
import dev.nightjar.mast.app.wiring.nettype.NetworkTypeEncodingModule
import dev.nightjar.mast.app.wiring.oem.OplusSaModeModule
import dev.nightjar.mast.app.wiring.oem.OplusSceneModule
import dev.nightjar.mast.app.wiring.radioactions.CellAvoidWiringModule
import dev.nightjar.mast.app.wiring.radioactions.ForwardingRevertWiringModule
import dev.nightjar.mast.app.wiring.radioactions.HookModeWiringModule
import dev.nightjar.mast.app.wiring.radioactions.RadioKillSwitchWiringModule
import dev.nightjar.mast.app.wiring.radioactions.SuplAgpsWiringModule
import dev.nightjar.mast.app.wiring.roottoggle.RootToggleEncodingModule
import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import dev.nightjar.mast.ui.protect.rules.attack.ATTACK_RULES
import dev.nightjar.mast.ui.protect.rules.wifi.WIFI_RULES
import java.io.File
import org.junit.Test

/**
 * The values that the screens store for a shield reach the modem only when two things hold:
 * - the policy presets name the feature. The policy merge resolves only the features of the presets, so the
 *   override of a feature that they do not name never becomes a desired value, and the reconciler never plans it;
 * - the mechanism encoding of the feature's action encodes the value. A value that it does not encode is skipped
 *   as "not encoded" at every pass.
 *
 * The test checks both for every visible shield, for the values that the shield sheet stores (`on`, `off`), the
 * values of the Wi-Fi and attack rules, and the value that the call forwarding log stores. It also checks that the
 * level default that the sheet shows (the descriptor preset) is the value that the policy preset applies.
 */
class ShieldValueEncodingTest {
    private val presets: PresetSet = run {
        fun text(level: String) = File("../core/policy/src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private val catalog: List<FeatureDescriptor> = File("../core").listFiles().orEmpty()
        .map { File(it, "src/main/assets/features") }
        .filter { it.isDirectory }
        .flatMap { dir -> dir.listFiles { f -> f.extension == "yaml" }.orEmpty().toList() }
        .map { FeatureDescriptorYaml.decode(it.readText()) }

    /** The shields that Protect and the modem settings group list. */
    private val shields: List<FeatureDescriptor> =
        catalog.filter { it.kind == FeatureKind.ENFORCEMENT && it.shield.visible }

    /** The mechanism encodings that the app binds, by action ID, from the same providers that Hilt calls. */
    private val encodings: Map<String, MechanismEncoding> = mapOf(
        "coarse_location" to CoarseLocationWiringModule.coarseLocationEncoding(),
        "qcom_fake_bts_barring" to NvWriteWiringModule.fakeBtsBarringEncoding(),
        "disable_mdt" to NvWriteWiringModule.disableMdtEncoding(),
        "lpp_gating" to NvWriteWiringModule.lppGatingEncoding(),
        "legacy_positioning_knobs" to NvWriteWiringModule.legacyPositioningEncoding(),
        "reject_backoff" to NvWriteWiringModule.rejectBackoffEncoding(),
        "telemetry_firewall" to TelemetryFirewallWiringModule.telemetryFirewallEncoding(),
        "network_hint_policy" to NetworkHintWiringModule.networkHintEncoding(),
        "block_2g" to NetworkTypeEncodingModule.block2gEncoding(),
        "block_3g" to NetworkTypeEncodingModule.block3gEncoding(),
        "sa_n1_mode" to OplusSaModeModule.saModeEncoding(),
        "ignore_legacy_redirect" to OplusSceneModule.ignoreLegacyRedirectEncoding(),
        "disable_log_upload" to PolicyReconcileWiringModule.logUploadEncoding(),
        "avoid_suspect_cell" to CellAvoidWiringModule.avoidSuspectCellEncoding(),
        "esim_change_confirm" to HookModeWiringModule.esimConfirmEncoding(),
        "radio_kill_switch" to RadioKillSwitchWiringModule.radioKillSwitchEncoding(),
        "supl_xtra_control" to SuplAgpsWiringModule.suplAgpsEncoding(),
        "forwarding_revert" to ForwardingRevertWiringModule.forwardingRevertEncoding(),
        "require_encryption" to RootToggleEncodingModule.requireEncryptionEncoding(),
        "volte_vowifi_kill" to RootToggleEncodingModule.volteVowifiEncoding(),
        "transparency_events" to RootToggleEncodingModule.transparencyEncoding(),
    )

    private fun encodes(featureId: String, value: String): Boolean {
        val canonical = encodings[featureId]?.encode(value) ?: return false
        return CanonicalValue.isHexBytes(canonical)
    }

    @Test
    fun theCatalogHasShields() {
        assertWithMessage("visible shields in the catalog").that(shields.size).isAtLeast(MIN_SHIELDS)
    }

    @Test
    fun everyShieldHasAPresetEntryAtEveryLevel() {
        for (shield in shields) {
            for (level in Level.entries) {
                assertWithMessage("${shield.id} has no entry in the ${level.name.lowercase()} preset, so its switch never applies")
                    .that(presets.forLevel(level).entry(shield.id))
                    .isNotNull()
            }
        }
    }

    @Test
    fun theCallForwardingLogSwitchHasAPresetEntry() {
        // The call forwarding log stores "on" for this feature to cancel the forwarding.
        for (level in Level.entries) {
            assertWithMessage("forwarding_revert in the ${level.name.lowercase()} preset")
                .that(presets.forLevel(level).entry(FORWARDING_REVERT))
                .isNotNull()
        }
        assertWithMessage("forwarding_revert encodes on").that(encodes(FORWARDING_REVERT, ON)).isTrue()
    }

    @Test
    fun everyShieldHasAnEncoding() {
        for (shield in shields) {
            assertWithMessage("${shield.id} has no mechanism encoding").that(encodings).containsKey(shield.id)
        }
    }

    @Test
    fun theSheetValuesOnAndOffEncodeForEveryShield() {
        for (shield in shields) {
            assertWithMessage("${shield.id} encodes on").that(encodes(shield.id, ON)).isTrue()
            assertWithMessage("${shield.id} encodes off").that(encodes(shield.id, OFF)).isTrue()
        }
    }

    @Test
    fun theRulesScreenValuesEncode() {
        for (spec in WIFI_RULES + ATTACK_RULES) {
            // The attack rule "Lock down on attack" starts the lockdown session itself and has no action.
            if (spec.featureId !in encodings) continue
            for (choice in spec.choices.filterNotNull()) {
                assertWithMessage("${spec.featureId} encodes $choice").that(encodes(spec.featureId, choice)).isTrue()
            }
        }
    }

    @Test
    fun everyPresetValueOfAShieldEncodes() {
        for (shield in shields) {
            for (level in Level.entries) {
                val entry = presets.forLevel(level).entry(shield.id) ?: continue
                for (value in listOfNotNull(entry.value.wire, entry.whenUnmet?.wire)) {
                    assertWithMessage("${shield.id} at ${level.name.lowercase()} encodes $value")
                        .that(encodes(shield.id, value))
                        .isTrue()
                }
            }
        }
    }

    @Test
    fun theLevelDefaultOfTheSheetIsTheValueThatThePresetApplies() {
        for (shield in shields) {
            for (level in Level.entries) {
                val entry = presets.forLevel(level).entry(shield.id) ?: continue
                val shown = wireOf(shield.presets.of(level)) ?: continue
                val applied = appliedValues(entry)
                val encoding = encodings[shield.id]
                val same = if (encoding == null) {
                    shown in applied
                } else {
                    val want = encoding.encode(shown)
                    want != null && applied.any { encoding.encode(it) == want }
                }
                assertWithMessage("${shield.id} at ${level.name.lowercase()}: the sheet shows $shown, the preset applies $applied")
                    .that(same)
                    .isTrue()
            }
        }
    }

    /** The values that a preset cell can apply: the value, and the unmet value of a conditional cell. */
    private fun appliedValues(entry: PresetEntry): List<String> = listOfNotNull(entry.value.wire, entry.whenUnmet?.wire)

    private fun dev.nightjar.mast.core.api.feature.Presets.of(level: Level): PresetValue = when (level) {
        Level.WATCH -> watch
        Level.GUARD -> guard
        Level.LOCKDOWN -> lockdown
    }

    /** The feature value of a descriptor preset, or null for a preset that is no feature value (detect). */
    private fun wireOf(value: PresetValue): String? = when (value) {
        PresetValue.Off, PresetValue.ShieldOff -> OFF
        PresetValue.On, PresetValue.ShieldOn, PresetValue.OnWhereAvailable -> ON
        PresetValue.Suggest -> "suggest"
        PresetValue.AutoOnLikelyAttack -> "auto:likely_attack"
        PresetValue.AutoOnWorthALook -> "auto:worth_a_look"
        is PresetValue.Mode -> value.text
        else -> null
    }

    private companion object {
        const val ON = "on"
        const val OFF = "off"
        const val FORWARDING_REVERT = "forwarding_revert"
        const val MIN_SHIELDS = 15
    }
}
