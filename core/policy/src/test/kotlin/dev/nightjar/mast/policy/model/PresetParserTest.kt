package dev.nightjar.mast.policy.model

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import java.io.File
import org.junit.Test

class PresetParserTest {

    private fun bundled(level: String): String = File("src/main/assets/presets/$level.json").readText()

    private fun entryJson(extra: String = "", value: String = """{"kind":"on"}""", conditions: String = "[]") =
        """{"key":"block_2g","value":$value,"capabilities":["ctl.net_type.disable_2g"],""" +
            """"minInstallLevel":"L1","conditions":$conditions$extra}"""

    private fun presetJson(vararg entries: String, level: String = "guard") =
        """{"schemaVersion":1,"level":"$level","entries":[${entries.joinToString(",")}]}"""

    private fun reason(text: String): String = (PresetParser.parse(text) as PresetParseResult.Invalid).reason

    @Test
    fun theBundledPresetsReadAsOneSet() {
        val result = PresetParser.parseSet(bundled("watch"), bundled("guard"), bundled("lockdown"))

        val set = (result as PresetSetResult.Ok).presets
        assertThat(set.keys).contains("block_2g")
        assertThat(set.guard.entry("supl_xtra_control")!!.value).isEqualTo(FeatureValue.Mode("strip_imsi"))
        assertThat(set.guard.entry("call_forwarding_watchdog")!!.value).isEqualTo(FeatureValue.IntervalHours(6))
        assertThat(set.guard.entry("block_3g")!!.shield).isTrue()
    }

    @Test
    fun noBundledPresetAvoidsATowerOnItsOwn() {
        val set = (PresetParser.parseSet(bundled("watch"), bundled("guard"), bundled("lockdown")) as PresetSetResult.Ok).presets

        // Only the user's untrusted tower marks drive the avoid. A preset never turns it on by an incident verdict.
        for (preset in listOf(set.watch, set.guard, set.lockdown)) {
            assertThat(preset.entry("avoid_suspect_cell")!!.value).isNotInstanceOf(FeatureValue.Auto::class.java)
        }
    }

    @Test
    fun conditionalCellsKeepTheirConditionsAndUnmetValue() {
        val set = (PresetParser.parseSet(bundled("watch"), bundled("guard"), bundled("lockdown")) as PresetSetResult.Ok).presets

        val towers = set.lockdown.entry("unknown_towers")!!
        assertThat(towers.conditionMatch).isEqualTo(ConditionMatch.ANY)
        assertThat(towers.conditions).containsExactly(
            PresetCondition.Proof("avoid_suspect_cell.mechanism_proven"),
            PresetCondition.Proof("oplus_pseudo_cell.mechanism_proven"),
        )
        assertThat(towers.whenUnmet).isEqualTo(FeatureValue.Off)
        val volte = set.lockdown.entry("volte_vowifi_kill")!!
        assertThat(volte.conditions).contains(PresetCondition.Capability(CapabilityId("ctl.ims.volte")))
        assertThat(volte.whenUnmet).isEqualTo(FeatureValue.Mode("vowifi_off"))
    }

    @Test
    fun aValidEntryReads() {
        val preset = (PresetParser.parse(presetJson(entryJson())) as PresetParseResult.Ok).preset

        assertThat(preset.level).isEqualTo(Level.GUARD)
        val entry = preset.entry("block_2g")!!
        assertThat(entry.minInstallLevel).isEqualTo(InstallLevel.L1)
        assertThat(entry.capabilities).containsExactly(CapabilityId("ctl.net_type.disable_2g"))
    }

    @Test
    fun badFilesAreRefusedWithAReason() {
        assertThat(reason("")).startsWith("not valid JSON")
        assertThat(reason("{")).startsWith("not valid JSON")
        assertThat(reason("[1]")).isEqualTo("not a JSON object")
        assertThat(reason("\"text\"")).isEqualTo("not a JSON object")
        assertThat(reason(" ".repeat(PresetJson.MAX_CHARS + 1))).contains("larger than")
        assertThat(reason("""{"schemaVersion":"1","level":"guard","entries":[]}""")).contains("schema version")
        assertThat(reason(presetJson(entryJson(extra = ""","shield":"true"""")))).contains("shield")
        assertThat(reason("""{"schemaVersion":2,"level":"guard","entries":[]}""")).contains("schema version")
        assertThat(reason("""{"schemaVersion":1,"level":"max","entries":[]}""")).isEqualTo("unknown level")
        assertThat(reason(presetJson())).contains("1 to")
        assertThat(reason(presetJson(entryJson(), entryJson()))).isEqualTo("two entries have the same key")
        assertThat(reason(presetJson(entryJson(extra = ""","colour":"red"""")))).contains("unexpected field")
        assertThat(reason(presetJson(entryJson(value = """{"kind":"maybe"}""")))).contains("bad value")
        assertThat(reason(presetJson(entryJson(value = """{"kind":"on","mode":"x"}""")))).contains("bad value")
        assertThat(reason(presetJson(entryJson(value = """{"kind":"interval_hours","hours":0}""")))).contains("bad value")
        assertThat(reason(presetJson(entryJson(value = """{"kind":"interval_hours","hours":1.5}""")))).contains("bad value")
    }

    @Test
    fun conditionalCellsNeedMatchAndUnmetValueAndPlainCellsHaveNone() {
        val proof = """[{"kind":"proof","key":"lpp_gating.restore_proven"}]"""

        assertThat(reason(presetJson(entryJson(conditions = proof)))).contains("conditionMatch")
        assertThat(reason(presetJson(entryJson(conditions = proof, extra = ""","conditionMatch":"all"""")))).contains("whenUnmet")
        assertThat(reason(presetJson(entryJson(extra = ""","conditionMatch":"all"""")))).contains("plain cell")
        val ok = entryJson(conditions = proof, extra = ""","conditionMatch":"all","whenUnmet":{"kind":"off"}""")
        assertThat(PresetParser.parse(presetJson(ok))).isInstanceOf(PresetParseResult.Ok::class.java)
    }

    @Test
    fun badCapabilityIdsAreRefusedWithoutThrowing() {
        val bad = """{"key":"block_2g","value":{"kind":"on"},"capabilities":["nope"],"minInstallLevel":"L1","conditions":[]}"""

        assertThat(reason(presetJson(bad))).contains("bad capability ID")
    }

    @Test
    fun theSetRefusesAFileForTheWrongLevelOrDifferentFeatures() {
        val guard = presetJson(entryJson())
        assertThat((PresetParser.parseSet(guard, guard, guard) as PresetSetResult.Invalid).reason).contains("watch")

        val other = """{"key":"block_3g","value":{"kind":"on"},"capabilities":[],"minInstallLevel":"L1","conditions":[]}"""
        val result = PresetParser.parseSet(
            presetJson(entryJson(), level = "watch"),
            presetJson(entryJson(), level = "guard"),
            presetJson(other, level = "lockdown"),
        )
        assertThat((result as PresetSetResult.Invalid).reason).isEqualTo("the presets name different features")
    }

    @Test
    fun theJsonReaderGivesATypedResultAndNeverThrows() {
        for (bad in listOf("{", """{"a":"\q"}""", """{"a":"\u12"}""", """{"a":1} x""", "[".repeat(10_000))) {
            assertThat(PresetJson.parse(bad)).isInstanceOf(JsonReadResult.Malformed::class.java)
        }
        val tooLarge = PresetJson.parse(" ".repeat(PresetJson.MAX_CHARS + 1))
        assertThat(tooLarge).isEqualTo(JsonReadResult.TooLarge(PresetJson.MAX_CHARS + 1))
        assertThat(PresetJson.parse("""{"a":[true,null,-1.5e3]}""")).isInstanceOf(JsonReadResult.Ok::class.java)
    }

    @Test
    fun featureValuesRoundTripThroughTheirText() {
        val values = listOf(
            FeatureValue.On,
            FeatureValue.Off,
            FeatureValue.Suggest,
            FeatureValue.Auto(AutoTrigger.LIKELY_ATTACK),
            FeatureValue.Auto(AutoTrigger.WORTH_A_LOOK),
            FeatureValue.Mode("strip_imsi"),
            FeatureValue.IntervalHours(6),
        )
        for (v in values) assertThat(FeatureValue.parse(v.wire)).isEqualTo(v)
        for (bad in listOf("", "ON", "auto:", "auto:always", "mode:Bad", "interval_hours:0", "interval_hours:x", "held:none")) {
            assertThat(FeatureValue.parse(bad)).isNull()
        }
    }
}
