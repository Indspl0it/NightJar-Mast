package dev.nightjar.mast.dal.registry.lint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.lint.LintFixtures.MAP_ID
import dev.nightjar.mast.dal.registry.lint.LintFixtures.lint
import dev.nightjar.mast.dal.registry.lint.LintFixtures.list
import dev.nightjar.mast.dal.registry.lint.LintFixtures.map
import dev.nightjar.mast.dal.registry.lint.LintFixtures.obj
import dev.nightjar.mast.dal.registry.lint.LintFixtures.objAt
import dev.nightjar.mast.dal.registry.lint.LintFixtures.profile
import org.junit.Test

/**
 * Checks that the schemas declare but that no schema validator runs on: rule members, argument
 * references, enum values, enrich fields, file versions and mask range order.
 */
class RuleShapeLintTest {

    private val profileFile = "devices/example-phone.json"
    private val mapFile = "f3maps/$MAP_ID.json"

    private fun rules(m: MutableMap<String, Any?>): MutableList<Any?> = m.list("rules")

    private fun emitRule(m: MutableMap<String, Any?>): MutableMap<String, Any?> = rules(m).objAt(0)

    private fun enrichRule(m: MutableMap<String, Any?>): MutableMap<String, Any?> = rules(m).objAt(1)

    /** Map errors only, as (pointer, rule). No profile is linted, so no profile error follows. */
    private fun mapErrors(m: MutableMap<String, Any?>): List<Pair<String, LintRule>> =
        lint(emptyList(), listOf(m)).errors.map {
            assertThat(it.file).isEqualTo(mapFile)
            it.pointer to it.rule
        }

    private fun profileErrors(p: MutableMap<String, Any?>): List<Pair<String, LintRule>> = lint(listOf(p)).errors.map {
        assertThat(it.file).isEqualTo(profileFile)
        it.pointer to it.rule
    }

    @Test
    fun theBaseMapIsClean() {
        assertThat(mapErrors(map())).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // Enrich fields against the target body

    @Test
    fun enrichFieldThatIsNotInTheTargetBodyIsRejected() {
        val m = map()
        // reason is a field of ModemCrash, not of RegistrationState, the type of the target rule.
        enrichRule(m).obj("enrich").obj("fields")["reason"] = "x"

        assertThat(mapErrors(m))
            .containsExactly("/rules/1/enrich/fields/reason" to LintRule.UNKNOWN_EVENT_FIELD)
    }

    @Test
    fun enrichFieldEnumValueIsCheckedAgainstTheTargetBody() {
        val m = map()
        enrichRule(m).obj("enrich").obj("fields")["state"] = "STATE_NOT_A_VALUE"

        assertThat(mapErrors(m))
            .containsExactly("/rules/1/enrich/fields/state" to LintRule.UNKNOWN_ENUM_VALUE)
    }

    @Test
    fun enrichWithoutFieldsOrWithEmptyFieldsIsRejected() {
        val empty = map()
        enrichRule(empty).obj("enrich")["fields"] = linkedMapOf<String, Any?>()
        assertThat(mapErrors(empty)).containsExactly("/rules/1/enrich/fields" to LintRule.RULE_SHAPE)

        val missing = map()
        enrichRule(missing).obj("enrich").remove("fields")
        assertThat(mapErrors(missing)).containsExactly("/rules/1/enrich/fields" to LintRule.RULE_SHAPE)
    }

    // ---------------------------------------------------------------------------------------------
    // Arguments

    @Test
    fun argReferenceToAnUndeclaredArgumentIsRejected() {
        val inEnrich = map()
        enrichRule(inEnrich).obj("enrich").obj("fields")["plmn_mcc"] = linkedMapOf("arg" to "mnc")
        assertThat(mapErrors(inEnrich))
            .containsExactly("/rules/1/enrich/fields/plmn_mcc/arg" to LintRule.ARG_REFERENCE)

        val inEmit = map()
        emitRule(inEmit).obj("emit").obj("fields")["plmn_mnc"] = linkedMapOf("arg" to "mnc")
        assertThat(mapErrors(inEmit))
            .containsExactly("/rules/0/emit/fields/plmn_mnc/arg" to LintRule.ARG_REFERENCE)

        val notText = map()
        enrichRule(notText).obj("enrich").obj("fields")["plmn_mcc"] = linkedMapOf("arg" to 0)
        assertThat(mapErrors(notText))
            .containsExactly("/rules/1/enrich/fields/plmn_mcc/arg" to LintRule.ARG_REFERENCE)
    }

    @Test
    fun valuesTableForAnUndeclaredArgumentIsRejected() {
        val m = map()
        enrichRule(m)["values"] = linkedMapOf("other" to linkedMapOf("0" to "x"))

        assertThat(mapErrors(m)).containsExactly("/rules/1/values/other" to LintRule.ARG_REFERENCE)
    }

    @Test
    fun valuesTableWithABadRawKeyOrShapeIsRejected() {
        val badKey = map()
        enrichRule(badKey)["values"] = linkedMapOf("mcc" to linkedMapOf("0x1" to "x"))
        assertThat(mapErrors(badKey)).containsExactly("/rules/1/values/mcc/0x1" to LintRule.RULE_SHAPE)

        val notTable = map()
        enrichRule(notTable)["values"] = linkedMapOf("mcc" to "x")
        assertThat(mapErrors(notTable)).containsExactly("/rules/1/values/mcc" to LintRule.RULE_SHAPE)
    }

    @Test
    fun argumentPositionOutsideZeroToThirtyOneIsRejected() {
        for (bad in listOf<Any?>(-1, 32, 1.5, "0", null)) {
            val m = map()
            enrichRule(m).obj("args")["mcc"] = bad

            assertThat(mapErrors(m)).containsExactly("/rules/1/args/mcc" to LintRule.RULE_SHAPE)
        }
        for (good in listOf(0, 31)) {
            val m = map()
            enrichRule(m).obj("args")["mcc"] = good

            assertThat(mapErrors(m)).isEmpty()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Rule members

    @Test
    fun ruleWithoutFileOrPatternIsRejected() {
        for (key in listOf("file", "pattern")) {
            val missing = map()
            emitRule(missing).remove(key)
            assertThat(mapErrors(missing)).containsExactly("/rules/0/$key" to LintRule.RULE_SHAPE)

            val empty = map()
            emitRule(empty)[key] = ""
            assertThat(mapErrors(empty)).containsExactly("/rules/0/$key" to LintRule.RULE_SHAPE)
        }
    }

    @Test
    fun verifiedOutsideProvenAndPendingIsRejected() {
        for (bad in listOf<Any?>("maybe", "PROVEN", 1)) {
            val m = map()
            emitRule(m)["verified"] = bad

            assertThat(mapErrors(m)).containsExactly("/rules/0/verified" to LintRule.RULE_SHAPE)
        }
        val missing = map()
        emitRule(missing).remove("verified")
        assertThat(mapErrors(missing)).containsExactly("/rules/0/verified" to LintRule.RULE_SHAPE)
    }

    @Test
    fun withinMsOutsideOneTo60000IsRejected() {
        for (bad in listOf<Any?>(0, -5, 60_001, 2.5, "100")) {
            val m = map()
            enrichRule(m).obj("enrich")["within_ms"] = bad

            assertThat(mapErrors(m)).containsExactly("/rules/1/enrich/within_ms" to LintRule.RULE_SHAPE)
        }
        val missing = map()
        enrichRule(missing).obj("enrich").remove("within_ms")
        assertThat(mapErrors(missing)).containsExactly("/rules/1/enrich/within_ms" to LintRule.RULE_SHAPE)

        for (good in listOf(1, 60_000)) {
            val m = map()
            enrichRule(m).obj("enrich")["within_ms"] = good
            assertThat(mapErrors(m)).isEmpty()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Enum values

    @Test
    fun enumConstantThatIsNotAValueNameIsRejected() {
        val m = map()
        emitRule(m).obj("emit").obj("fields")["state"] = "REGISTRATION_STATE_REGISTERED"

        assertThat(mapErrors(m)).containsExactly("/rules/0/emit/fields/state" to LintRule.UNKNOWN_ENUM_VALUE)
    }

    @Test
    fun enumGivenAsANumberOrListIsRejected() {
        for (bad in listOf<Any?>(1, true, null, mutableListOf("NET_TYPE_LTE"))) {
            val m = map()
            emitRule(m).obj("emit").obj("fields")["net_type"] = bad

            assertThat(mapErrors(m)).containsExactly("/rules/0/emit/fields/net_type" to LintRule.UNKNOWN_ENUM_VALUE)
        }
    }

    @Test
    fun valueTableResultsForAnEnumFieldMustBeValueNames() {
        val m = map()
        val rule = emitRule(m)
        rule["args"] = linkedMapOf("st" to 0)
        rule["values"] = linkedMapOf(
            "st" to linkedMapOf("1" to "STATE_REGISTERED_HOME", "2" to "HOME", "3" to 3),
        )
        rule.obj("emit").obj("fields")["state"] = linkedMapOf("arg" to "st")

        assertThat(mapErrors(m)).containsExactly(
            "/rules/0/values/st/2" to LintRule.UNKNOWN_ENUM_VALUE,
            "/rules/0/values/st/3" to LintRule.UNKNOWN_ENUM_VALUE,
        )
    }

    @Test
    fun unspecifiedEnumConstantIsRejectedInEmitAndEnrich() {
        val inEmit = map()
        emitRule(inEmit).obj("emit").obj("fields")["net_type"] = "NET_TYPE_UNSPECIFIED"
        assertThat(mapErrors(inEmit))
            .containsExactly("/rules/0/emit/fields/net_type" to LintRule.UNKNOWN_ENUM_VALUE)

        val inEnrich = map()
        enrichRule(inEnrich).obj("enrich").obj("fields")["state"] = "STATE_UNSPECIFIED"
        val report = lint(emptyList(), listOf(inEnrich))
        assertThat(report.errors.map { it.pointer to it.rule })
            .containsExactly("/rules/1/enrich/fields/state" to LintRule.UNKNOWN_ENUM_VALUE)
        assertThat(report.errors.single().message).contains("STATE_UNSPECIFIED")
    }

    @Test
    fun unspecifiedEnumResultInAValueTableIsRejected() {
        val m = map()
        val rule = emitRule(m)
        rule["args"] = linkedMapOf("st" to 0)
        rule["values"] = linkedMapOf(
            "st" to linkedMapOf("0" to "STATE_UNSPECIFIED", "1" to "STATE_REGISTERED_HOME"),
        )
        rule.obj("emit").obj("fields")["state"] = linkedMapOf("arg" to "st")

        assertThat(mapErrors(m)).containsExactly("/rules/0/values/st/0" to LintRule.UNKNOWN_ENUM_VALUE)
    }

    @Test
    fun valueTableResultsForAPlainFieldAreNotChecked() {
        val m = map()
        val rule = enrichRule(m)
        rule["values"] = linkedMapOf("mcc" to linkedMapOf("1" to "001", "2" to 2))

        assertThat(mapErrors(m)).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // File versions

    @Test
    fun missingOrWrongSchemaVersionOrVersionIsRejected() {
        for (key in listOf("schemaVersion", "version")) {
            val p = profile()
            p.remove(key)
            assertThat(profileErrors(p)).containsExactly("/$key" to LintRule.FILE_VERSION)

            val m = map()
            m.remove(key)
            assertThat(mapErrors(m)).containsExactly("/$key" to LintRule.FILE_VERSION)
        }

        val p = profile()
        p["schemaVersion"] = 2
        p["version"] = 0
        assertThat(profileErrors(p)).containsExactly(
            "/schemaVersion" to LintRule.FILE_VERSION,
            "/version" to LintRule.FILE_VERSION,
        )

        val m = map()
        m["schemaVersion"] = "1"
        m["version"] = 1_000_001
        assertThat(mapErrors(m)).containsExactly(
            "/schemaVersion" to LintRule.FILE_VERSION,
            "/version" to LintRule.FILE_VERSION,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Mask range order

    private fun withLogCodes(vararg ranges: Pair<Int, Int>): MutableMap<String, Any?> {
        val p = profile()
        p.obj("mask_sets").obj("standard")["log_codes"] =
            ranges.map { (first, last) -> linkedMapOf("first" to first, "last" to last) }.toMutableList()
        return p
    }

    @Test
    fun overlappingMaskRangesAreRejected() {
        val p = withLogCodes(45056 to 45311, 45300 to 45400)

        assertThat(profileErrors(p)).containsExactly("/mask_sets/standard/log_codes/1" to LintRule.MASK_RANGE)
    }

    @Test
    fun maskRangesThatShareOneValueOverlap() {
        val p = withLogCodes(45056 to 45311, 45311 to 45400)

        assertThat(profileErrors(p)).containsExactly("/mask_sets/standard/log_codes/1" to LintRule.MASK_RANGE)
    }

    @Test
    fun rangeInsideAnEarlierWideRangeOverlapsEvenAfterANarrowOne() {
        // Range 2 does not touch range 1, but range 0 still covers it.
        val p = withLogCodes(0 to 10, 2 to 3, 5 to 6)

        val report = lint(listOf(p))

        assertThat(profileErrors(p)).containsExactly(
            "/mask_sets/standard/log_codes/1" to LintRule.MASK_RANGE,
            "/mask_sets/standard/log_codes/2" to LintRule.MASK_RANGE,
        )
        assertThat(report.errors.map { it.message }).containsExactly(
            "This range overlaps range 0.",
            "This range overlaps range 0.",
        )
    }

    @Test
    fun maskRangesNotSortedByFirstAreRejected() {
        val p = withLogCodes(45312 to 45400, 45056 to 45311)

        assertThat(profileErrors(p)).containsExactly("/mask_sets/standard/log_codes/1" to LintRule.MASK_RANGE)
    }

    @Test
    fun sortedAdjacentMaskRangesAreAccepted() {
        val p = withLogCodes(45056 to 45311, 45312 to 45400, 46000 to 46000)

        assertThat(profileErrors(p)).isEmpty()
    }

    @Test
    fun anInvalidRangeIsSkippedForTheOrderCheck() {
        // Range 1 has first after last. It gets its own error, and range 2 is compared with range 0.
        val p = withLogCodes(45056 to 45311, 45500 to 45400, 45312 to 45400)

        assertThat(profileErrors(p)).containsExactly("/mask_sets/standard/log_codes/1" to LintRule.MASK_RANGE)
    }

    @Test
    fun ssidRangesAreCheckedForOrderToo() {
        val p = profile()
        p.obj("mask_sets").obj("research")["ssid_ranges"] = mutableListOf(
            linkedMapOf("first" to 3000, "last" to 3013),
            linkedMapOf("first" to 3010, "last" to 3020),
        )

        assertThat(profileErrors(p)).containsExactly("/mask_sets/research/ssid_ranges/1" to LintRule.MASK_RANGE)
    }
}
