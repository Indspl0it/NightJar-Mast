package dev.nightjar.mast.dal.registry.lint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.lint.LintFixtures.MAIN_GUID
import dev.nightjar.mast.dal.registry.lint.LintFixtures.MAIN_SHA256
import dev.nightjar.mast.dal.registry.lint.LintFixtures.MAP_ID
import dev.nightjar.mast.dal.registry.lint.LintFixtures.OEM_SHA256
import dev.nightjar.mast.dal.registry.lint.LintFixtures.contract
import dev.nightjar.mast.dal.registry.lint.LintFixtures.lint
import dev.nightjar.mast.dal.registry.lint.LintFixtures.list
import dev.nightjar.mast.dal.registry.lint.LintFixtures.map
import dev.nightjar.mast.dal.registry.lint.LintFixtures.mapSource
import dev.nightjar.mast.dal.registry.lint.LintFixtures.obj
import dev.nightjar.mast.dal.registry.lint.LintFixtures.objAt
import dev.nightjar.mast.dal.registry.lint.LintFixtures.profile
import dev.nightjar.mast.dal.registry.lint.LintFixtures.profileSource
import org.junit.Test

class ProfileLinterTest {

    private val profileFile = "devices/example-phone.json"
    private val mapFile = "f3maps/$MAP_ID.json"

    /** The errors of [report] as (file, pointer, rule), for exact assertions. */
    private fun keys(report: LintReport): List<Triple<String, String, LintRule>> =
        report.errors.map { Triple(it.file, it.pointer, it.rule) }

    private fun nvEntry(p: MutableMap<String, Any?>): MutableMap<String, Any?> = p.list("nv_allowlist").objAt(0)

    private fun qdbs(p: MutableMap<String, Any?>): MutableList<Any?> = p.obj("qdb").list("qdbs")

    private fun rules(m: MutableMap<String, Any?>): MutableList<Any?> = m.list("rules")

    // ---------------------------------------------------------------------------------------------
    // Baseline

    @Test
    fun theSyntheticProfileAndMapAreClean() {
        val report = lint(listOf(profile()))

        assertThat(report.errors).isEmpty()
        assertThat(report.isClean).isTrue()
        assertThat(report.acceptedFiles).containsExactly(profileFile, mapFile).inOrder()
    }

    @Test
    fun everyErrorNamesTheFileAndAJsonPointer() {
        val p = profile()
        nvEntry(p).remove("encoding")
        val m = map()
        rules(m).objAt(0).obj("emit")["type"] = "NoSuchEvent"

        val report = lint(listOf(p), listOf(m))

        assertThat(report.errors).isNotEmpty()
        report.errors.forEach { error ->
            assertThat(error.file).isAnyOf(profileFile, mapFile)
            assertThat(error.pointer).matches("(/[^/]*)*")
            assertThat(error.toString()).startsWith("${error.file}#${error.pointer}: ")
        }
        assertThat(report.errors.map { it.location }).containsAtLeast(
            "$profileFile#/nv_allowlist/0/encoding",
            "$mapFile#/rules/0/emit/type",
        )
    }

    // ---------------------------------------------------------------------------------------------
    // nv_allowlist

    @Test
    fun nvAllowlistEntryWithoutEncodingAppliesOrRevertIsRejected() {
        for (key in listOf("encoding", "applies", "revert")) {
            val p = profile()
            nvEntry(p).remove(key)

            val report = lint(listOf(p))

            assertThat(keys(report))
                .containsExactly(Triple(profileFile, "/nv_allowlist/0/$key", LintRule.NV_ALLOWLIST_ENTRY))
        }
    }

    @Test
    fun nvAllowlistEntryWithAWrongTypeOrValueIsRejected() {
        val p = profile()
        nvEntry(p)["encoding"] = 7
        nvEntry(p)["applies"] = "sometimes"
        nvEntry(p)["revert"] = ""

        val report = lint(listOf(p))

        assertThat(keys(report)).containsExactly(
            Triple(profileFile, "/nv_allowlist/0/applies", LintRule.NV_ALLOWLIST_ENTRY),
            Triple(profileFile, "/nv_allowlist/0/encoding", LintRule.NV_ALLOWLIST_ENTRY),
            Triple(profileFile, "/nv_allowlist/0/revert", LintRule.NV_ALLOWLIST_ENTRY),
        )
    }

    @Test
    fun nvAllowlistPathMustBeCanonicalAndUnique() {
        for (bad in listOf("nv/x", "/nv//x", "/nv/x/", "/nv/../x", "/nv/./x", "/", "/nv/x y")) {
            val p = profile()
            nvEntry(p)["path"] = bad

            assertThat(keys(lint(listOf(p))))
                .containsExactly(Triple(profileFile, "/nv_allowlist/0/path", LintRule.NV_ALLOWLIST_ENTRY))
        }

        val p = profile()
        p.list("nv_allowlist").add(LinkedHashMap(nvEntry(p)))
        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/nv_allowlist/1/path", LintRule.NV_ALLOWLIST_ENTRY))
    }

    // ---------------------------------------------------------------------------------------------
    // unsupported_capabilities

    private fun unsupported(id: Any?, reason: Any?): MutableMap<String, Any?> =
        linkedMapOf<String, Any?>("id" to id, "reason" to reason)

    @Test
    fun aProfileWithoutUnsupportedCapabilitiesIsClean() {
        assertThat(lint(listOf(profile())).errors).isEmpty()
    }

    @Test
    fun validUnsupportedCapabilitiesAreClean() {
        val p = profile()
        p["unsupported_capabilities"] = mutableListOf<Any?>(
            unsupported("ctl.cipher.require", "modem_unsupported"),
            unsupported("ctl.transparency.enable", "oem_absent"),
        )

        assertThat(lint(listOf(p)).errors).isEmpty()
    }

    @Test
    fun unsupportedCapabilityWithABadIdOrReasonIsRejected() {
        val p = profile()
        p["unsupported_capabilities"] = mutableListOf<Any?>(
            unsupported("Cipher", "modem_unsupported"),
            unsupported("ctl.cipher.require", "because"),
            unsupported(7, "modem_unsupported"),
            unsupported("ctl.n1.mode", 7),
        )

        assertThat(keys(lint(listOf(p)))).containsExactly(
            Triple(profileFile, "/unsupported_capabilities/0/id", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/1/reason", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/2/id", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/3/reason", LintRule.UNSUPPORTED_CAPABILITY),
        )
    }

    @Test
    fun unsupportedCapabilityMissingAMemberOrWithAnExtraKeyIsRejected() {
        val p = profile()
        p["unsupported_capabilities"] = mutableListOf<Any?>(
            linkedMapOf<String, Any?>("reason" to "modem_unsupported"),
            linkedMapOf<String, Any?>("id" to "ctl.cipher.require"),
            linkedMapOf<String, Any?>("id" to "ctl.n1.mode", "reason" to "oem_absent", "note" to "x"),
            "ctl.cipher.require",
        )

        assertThat(keys(lint(listOf(p)))).containsExactly(
            Triple(profileFile, "/unsupported_capabilities/0/id", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/1/reason", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/2/note", LintRule.UNSUPPORTED_CAPABILITY),
            Triple(profileFile, "/unsupported_capabilities/3", LintRule.UNSUPPORTED_CAPABILITY),
        )
    }

    @Test
    fun unsupportedCapabilitiesMustBeAListWithoutRepeatedIds() {
        val notList = profile()
        notList["unsupported_capabilities"] = "ctl.cipher.require"
        assertThat(keys(lint(listOf(notList))))
            .containsExactly(Triple(profileFile, "/unsupported_capabilities", LintRule.UNSUPPORTED_CAPABILITY))

        val repeated = profile()
        repeated["unsupported_capabilities"] = mutableListOf<Any?>(
            unsupported("ctl.cipher.require", "modem_unsupported"),
            unsupported("ctl.cipher.require", "oem_absent"),
        )
        assertThat(keys(lint(listOf(repeated)))).containsExactly(
            Triple(profileFile, "/unsupported_capabilities/1/id", LintRule.UNSUPPORTED_CAPABILITY),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // F3 map reference and digests

    @Test
    fun f3MapReferenceToAMissingMapIsRejected() {
        val p = profile()
        p.obj("qdb")["f3_map"] = "no-such-map"

        val report = lint(listOf(p))

        assertThat(keys(report)).containsExactly(Triple(profileFile, "/qdb/f3_map", LintRule.F3_MAP_MISSING))
        assertThat(report.errors.single().message).contains("no-such-map")
    }

    @Test
    fun f3MapReferenceWithNoMapsAtAllIsRejected() {
        val report = lint(listOf(profile()), maps = emptyList())

        assertThat(keys(report)).containsExactly(Triple(profileFile, "/qdb/f3_map", LintRule.F3_MAP_MISSING))
    }

    @Test
    fun profileReferringToAMapWithErrorsIsRejectedToo() {
        val m = map()
        rules(m).objAt(0).obj("emit")["type"] = "NoSuchEvent"

        val report = lint(listOf(profile()), listOf(m))

        assertThat(keys(report)).containsExactly(
            Triple(profileFile, "/qdb/f3_map", LintRule.F3_MAP_MISSING),
            Triple(mapFile, "/rules/0/emit/type", LintRule.UNKNOWN_EVENT_TYPE),
        )
        assertThat(report.errorsFor(profileFile).single().message).contains("lint errors")
        assertThat(report.acceptedFiles).isEmpty()
    }

    @Test
    fun mainDigestMissingFromTheMapIsRejected() {
        val m = map()
        m.obj("qdb_match")["qdb_sha256"] = mutableListOf(OEM_SHA256)

        val report = lint(listOf(profile()), listOf(m))

        assertThat(keys(report))
            .containsExactly(Triple(profileFile, "/qdb/qdbs/0/sha256", LintRule.F3_MAP_DIGEST_MISMATCH))
    }

    @Test
    fun upperCaseDigestsAndGuidsAreRejectedAsInTheSchema() {
        val upper = "00000000000000000000000000000000000000000000000000000000000000AB"
        val p = profile()
        qdbs(p).objAt(1)["sha256"] = upper
        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/qdb/qdbs/1/sha256", LintRule.SHA256_FORMAT))

        val m = map()
        m.obj("qdb_match").list("qdb_sha256").add(upper)
        assertThat(keys(lint(emptyList(), listOf(m))))
            .containsExactly(Triple(mapFile, "/qdb_match/qdb_sha256/1", LintRule.SHA256_FORMAT))

        val g = profile()
        qdbs(g).objAt(1)["guid"] = "0000000000004000800000000000000A"
        assertThat(keys(lint(listOf(g))))
            .containsExactly(Triple(profileFile, "/qdb/qdbs/1/guid", LintRule.QDB_GUID))
    }

    // ---------------------------------------------------------------------------------------------
    // qdbs

    @Test
    fun sha256ThatIsNot64HexCharactersIsRejected() {
        val bad = listOf(MAIN_SHA256.dropLast(1), MAIN_SHA256 + "0", "g" + MAIN_SHA256.drop(1), "", 5)
        for (value in bad) {
            val p = profile()
            qdbs(p).objAt(1)["sha256"] = value

            assertThat(keys(lint(listOf(p))))
                .containsExactly(Triple(profileFile, "/qdb/qdbs/1/sha256", LintRule.SHA256_FORMAT))

            val m = map()
            m.obj("qdb_match").list("qdb_sha256").add(value)

            // No profile here: a profile would also fail, because its map has an error.
            assertThat(keys(lint(emptyList(), listOf(m))))
                .containsExactly(Triple(mapFile, "/qdb_match/qdb_sha256/1", LintRule.SHA256_FORMAT))
        }
    }

    @Test
    fun qdbEntryWithoutSha256IsRejected() {
        val p = profile()
        qdbs(p).objAt(1).remove("sha256")

        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/qdb/qdbs/1/sha256", LintRule.SHA256_FORMAT))
    }

    @Test
    fun duplicateGuidsAreRejected() {
        val p = profile()
        qdbs(p).objAt(1)["guid"] = MAIN_GUID

        val report = lint(listOf(p))

        assertThat(keys(report)).containsExactly(Triple(profileFile, "/qdb/qdbs/1/guid", LintRule.QDB_GUID))
        assertThat(report.errors.single().message).contains("Entry 0")
    }

    @Test
    fun guidWithWrongFormatIsRejected() {
        for (value in listOf("0000-0000", MAIN_GUID + "0", "z" + MAIN_GUID.drop(1), 3)) {
            val p = profile()
            qdbs(p).objAt(1)["guid"] = value

            assertThat(keys(lint(listOf(p))))
                .containsExactly(Triple(profileFile, "/qdb/qdbs/1/guid", LintRule.QDB_GUID))
        }
    }

    @Test
    fun noMainDatabaseIsRejected() {
        val p = profile()
        qdbs(p).objAt(0)["role"] = "modem_oem"

        assertThat(keys(lint(listOf(p)))).containsExactly(Triple(profileFile, "/qdb/qdbs", LintRule.QDB_MAIN_ROLE))
    }

    @Test
    fun noRoleAtAllIsRejected() {
        val p = profile()
        qdbs(p).objAt(0).remove("role")
        qdbs(p).objAt(1).remove("role")

        assertThat(keys(lint(listOf(p)))).containsExactly(Triple(profileFile, "/qdb/qdbs", LintRule.QDB_MAIN_ROLE))
    }

    @Test
    fun twoMainDatabasesAreRejected() {
        val p = profile()
        qdbs(p).objAt(1)["role"] = "main"

        val report = lint(listOf(p))

        assertThat(keys(report)).containsExactly(Triple(profileFile, "/qdb/qdbs/1/role", LintRule.QDB_MAIN_ROLE))
    }

    @Test
    fun unknownRoleIsRejected() {
        val p = profile()
        qdbs(p).objAt(1)["role"] = "backup"

        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/qdb/qdbs/1/role", LintRule.QDB_MAIN_ROLE))
    }

    @Test
    fun emptyQdbListIsRejected() {
        val p = profile()
        qdbs(p).clear()

        assertThat(keys(lint(listOf(p)))).containsExactly(Triple(profileFile, "/qdb/qdbs", LintRule.QDB_MAIN_ROLE))
    }

    // ---------------------------------------------------------------------------------------------
    // Mask sets

    @Test
    fun logCodeRangeWithFirstAfterLastIsRejected() {
        val p = profile()
        p.obj("mask_sets").obj("standard").list("log_codes").objAt(0)["first"] = 45312

        val report = lint(listOf(p))

        assertThat(keys(report))
            .containsExactly(Triple(profileFile, "/mask_sets/standard/log_codes/0", LintRule.MASK_RANGE))
        assertThat(report.errors.single().message).contains("45312")
    }

    @Test
    fun logCodeRangeWithFirstEqualToLastIsAccepted() {
        val p = profile()
        p.obj("mask_sets").obj("standard").list("log_codes").objAt(0)["last"] = 45056

        assertThat(lint(listOf(p)).errors).isEmpty()
    }

    @Test
    fun ssidRangeWithFirstAfterLastIsRejected() {
        val p = profile()
        p.obj("mask_sets").obj("research").list("ssid_ranges").objAt(0)["last"] = 2999

        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/mask_sets/research/ssid_ranges/0", LintRule.MASK_RANGE))
    }

    @Test
    fun rangeBoundsOutsideSixteenBitsOrNotWholeNumbersAreRejected() {
        val p = profile()
        p.obj("mask_sets").obj("standard").list("log_codes").objAt(0)["last"] = 65536
        val report = lint(listOf(p))
        assertThat(keys(report))
            .containsExactly(Triple(profileFile, "/mask_sets/standard/log_codes/0/last", LintRule.MASK_RANGE))

        val p2 = profile()
        p2.obj("mask_sets").obj("standard").list("log_codes").objAt(0)["first"] = "1"
        assertThat(keys(lint(listOf(p2)))).containsExactly(
            Triple(profileFile, "/mask_sets/standard/log_codes/0/first", LintRule.MISSING_OR_WRONG_TYPE),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Match blocks

    @Test
    fun overlappingMatchBlocksWithASharedPrefixAreRejectedOnBothFiles() {
        val a = profile("phone-a")
        val b = profile("phone-b")

        val report = lint(listOf(a, b))

        assertThat(keys(report)).containsExactly(
            Triple("devices/phone-a.json", "/match", LintRule.OVERLAPPING_MATCH),
            Triple("devices/phone-b.json", "/match", LintRule.OVERLAPPING_MATCH),
        )
        assertThat(report.errorsFor("devices/phone-a.json").single().message).contains("devices/phone-b.json")
        assertThat(report.errorsFor("devices/phone-b.json").single().message).contains("devices/phone-a.json")
    }

    @Test
    fun overlappingMatchBlocksWithNoPrefixesAreRejected() {
        val a = profile("phone-a")
        val b = profile("phone-b")
        a.obj("match").list("fingerprint_prefix").clear()
        b.obj("match").list("fingerprint_prefix").clear()

        assertThat(lint(listOf(a, b)).errors.map { it.rule })
            .containsExactly(LintRule.OVERLAPPING_MATCH, LintRule.OVERLAPPING_MATCH)
    }

    @Test
    fun overlapIgnoresCaseOfManufacturerModelAndPrefix() {
        val a = profile("phone-a")
        val b = profile("phone-b")
        b.obj("match")["manufacturer"] = "EXAMPLECO"
        b.obj("match")["model"] = mutableListOf("ex-1000")
        b.obj("match")["fingerprint_prefix"] = mutableListOf("exampleco/ex-1000/")

        assertThat(lint(listOf(a, b)).errors.map { it.rule })
            .containsExactly(LintRule.OVERLAPPING_MATCH, LintRule.OVERLAPPING_MATCH)
    }

    @Test
    fun sameModelWithDifferentPrefixesIsNotAnOverlap() {
        val a = profile("phone-a")
        val b = profile("phone-b")
        b.obj("match")["fingerprint_prefix"] = mutableListOf("ExampleCo/EX-1000/build-2/")
        val c = profile("phone-c")
        // An empty prefix list loses to any matching prefix, so it does not tie with a or b.
        c.obj("match").list("fingerprint_prefix").clear()

        assertThat(lint(listOf(a, b, c)).errors).isEmpty()
    }

    @Test
    fun differentModelsOrManufacturersAreNotAnOverlap() {
        val a = profile("phone-a")
        val b = profile("phone-b", model = "EX-2000")
        b.obj("match")["fingerprint_prefix"] = mutableListOf("ExampleCo/EX-1000/")
        val c = profile("phone-c")
        c.obj("match")["manufacturer"] = "OtherCo"

        assertThat(lint(listOf(a, b, c)).errors).isEmpty()
    }

    @Test
    fun matchWithoutModelsIsRejected() {
        val p = profile()
        p.obj("match").list("model").clear()

        assertThat(keys(lint(listOf(p))))
            .containsExactly(Triple(profileFile, "/match/model", LintRule.MISSING_OR_WRONG_TYPE))
    }

    // ---------------------------------------------------------------------------------------------
    // F3 rules

    @Test
    fun emitTypeThatIsNotAnEventBodyIsRejected() {
        val m = map()
        rules(m).objAt(0).obj("emit")["type"] = "NoSuchEvent"

        val report = lint(listOf(profile()), listOf(m))

        assertThat(keys(report)).contains(Triple(mapFile, "/rules/0/emit/type", LintRule.UNKNOWN_EVENT_TYPE))
        assertThat(report.errorsFor(mapFile).single().message).contains("NoSuchEvent")
    }

    @Test
    fun emitFieldThatIsNotInTheMessageIsRejected() {
        val m = map()
        rules(m).objAt(0).obj("emit").obj("fields")["cell_id"] = 1
        rules(m).objAt(0).obj("emit").obj("fields")["odd/name"] = 2

        val report = lint(listOf(profile()), listOf(m))

        assertThat(keys(report.copy(errors = report.errorsFor(mapFile)))).containsExactly(
            Triple(mapFile, "/rules/0/emit/fields/cell_id", LintRule.UNKNOWN_EVENT_FIELD),
            Triple(mapFile, "/rules/0/emit/fields/odd~1name", LintRule.UNKNOWN_EVENT_FIELD),
        )
    }

    @Test
    fun duplicateRuleIdsAreRejected() {
        val m = map()
        rules(m).add(LinkedHashMap(rules(m).objAt(0)))

        val report = lint(listOf(profile()), listOf(m))

        assertThat(report.errorsFor(mapFile).map { it.pointer to it.rule })
            .containsExactly("/rules/2/id" to LintRule.DUPLICATE_RULE_ID)
        assertThat(report.errorsFor(mapFile).single().message).contains("Rule 0")
    }

    @Test
    fun ruleWithBothOrNeitherEmitAndEnrichIsRejected() {
        val both = map()
        rules(both).objAt(1)["emit"] = linkedMapOf("type" to "ModemCrash", "fields" to linkedMapOf<String, Any?>())
        assertThat(lint(listOf(profile()), listOf(both)).errorsFor(mapFile).map { it.pointer to it.rule })
            .containsExactly("/rules/1" to LintRule.EMIT_OR_ENRICH)

        val neither = map()
        rules(neither).objAt(1).remove("enrich")
        assertThat(lint(listOf(profile()), listOf(neither)).errorsFor(mapFile).map { it.pointer to it.rule })
            .containsExactly("/rules/1" to LintRule.EMIT_OR_ENRICH)
    }

    @Test
    fun enrichOfAnUnknownRuleOrItselfIsRejected() {
        val unknown = map()
        rules(unknown).objAt(1).obj("enrich")["of"] = "no_such_rule"
        assertThat(lint(listOf(profile()), listOf(unknown)).errorsFor(mapFile).map { it.pointer to it.rule })
            .containsExactly("/rules/1/enrich/of" to LintRule.ENRICH_TARGET)

        val self = map()
        rules(self).objAt(1).obj("enrich")["of"] = "reg_cause"
        assertThat(lint(listOf(profile()), listOf(self)).errorsFor(mapFile).map { it.pointer to it.rule })
            .containsExactly("/rules/1/enrich/of" to LintRule.ENRICH_TARGET)
    }

    @Test
    fun enrichOfALaterEmitRuleIsAccepted() {
        val m = map()
        val enrich = rules(m).removeAt(1)
        rules(m).add(0, enrich)

        assertThat(lint(listOf(profile()), listOf(m)).errors).isEmpty()
    }

    @Test
    fun mapWithAnInvalidOrMissingIdIsRejected() {
        val bad = map()
        bad["map"] = "Bad Id"
        assertThat(keys(lint(emptyList(), listOf(bad))))
            .containsExactly(Triple("f3maps/Bad Id.json", "/map", LintRule.MAP_ID))

        val missing = map()
        missing.remove("map")
        val report = ProfileLinter(contract).lint(emptyList(), listOf(mapSource(missing, "f3maps/x.json")))
        assertThat(keys(report)).containsExactly(Triple("f3maps/x.json", "/map", LintRule.MAP_ID))
    }

    @Test
    fun twoMapsWithTheSameIdAreBothRejected() {
        val report = ProfileLinter(contract).lint(
            listOf(profileSource(profile())),
            listOf(mapSource(map(), "f3maps/one.json"), mapSource(map(), "f3maps/two.json")),
        )

        assertThat(keys(report)).containsExactly(
            Triple(profileFile, "/qdb/f3_map", LintRule.F3_MAP_MISSING),
            Triple("f3maps/one.json", "/map", LintRule.DUPLICATE_MAP_ID),
            Triple("f3maps/two.json", "/map", LintRule.DUPLICATE_MAP_ID),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Files, ids and JSON

    @Test
    fun invalidJsonIsRejectedAtTheRoot() {
        val report = ProfileLinter(contract).lint(
            listOf(LintSource(profileFile, "{\"profile\": }")),
            listOf(mapSource(map())),
        )

        // The pointer names the value that the parser was reading.
        assertThat(keys(report)).containsExactly(Triple(profileFile, "/profile", LintRule.JSON_SYNTAX))
        assertThat(report.errors.single().message).contains("Line 1")
        assertThat(report.acceptedFiles).containsExactly(mapFile)
    }

    @Test
    fun rootThatIsNotAnObjectIsRejected() {
        val report = ProfileLinter(contract).lint(listOf(LintSource(profileFile, "[]")), emptyList())

        assertThat(keys(report)).containsExactly(Triple(profileFile, "", LintRule.MISSING_OR_WRONG_TYPE))
    }

    @Test
    fun duplicateJsonKeysAreRejectedWithTheirPointer() {
        val text = LintFixtures.toJson(profile()).replaceFirst("\"chipset\":", "\"chipset\":\"x\",\"chipset\":")

        val report = ProfileLinter(contract).lint(listOf(LintSource(profileFile, text)), listOf(mapSource(map())))

        assertThat(keys(report)).containsExactly(Triple(profileFile, "/chipset", LintRule.DUPLICATE_KEY))
    }

    @Test
    fun profileIdMustBeValidAndEqualTheFileName() {
        val report = ProfileLinter(contract).lint(
            listOf(profileSource(profile(), "devices/other-name.json")),
            listOf(mapSource(map())),
        )
        assertThat(keys(report)).containsExactly(Triple("devices/other-name.json", "/profile", LintRule.PROFILE_ID))

        val bad = profile("Bad_ID")
        assertThat(keys(lint(listOf(bad))))
            .containsExactly(Triple("devices/Bad_ID.json", "/profile", LintRule.PROFILE_ID))
    }

    @Test
    fun twoProfilesWithTheSameIdAreBothRejected() {
        val b = profile(model = "EX-2000")
        val report = ProfileLinter(contract).lint(
            listOf(profileSource(profile()), profileSource(b, "sideload/example-phone.json")),
            listOf(mapSource(map())),
        )

        assertThat(report.errors.map { it.file to it.rule }).containsExactly(
            profileFile to LintRule.DUPLICATE_PROFILE_ID,
            "sideload/example-phone.json" to LintRule.DUPLICATE_PROFILE_ID,
        )
    }

    @Test
    fun duplicateFileNamesAreRejected() {
        val source = profileSource(profile())
        val report = ProfileLinter(contract).lint(listOf(source, source), listOf(mapSource(map())))

        assertThat(report.errors.map { it.rule }).contains(LintRule.DUPLICATE_FILE)
        assertThat(report.isAccepted(profileFile)).isFalse()
    }

    @Test
    fun missingRequiredSectionsAreReportedNotThrown() {
        val p = linkedMapOf<String, Any?>("profile" to "example-phone")

        val report = lint(listOf(p))

        assertThat(report.errors.map { it.pointer }).containsAtLeast(
            "/nv_allowlist",
            "/qdb",
            "/mask_sets",
            "/match",
        )
    }

    @Test
    fun wrongTypesEverywhereAreReportedNotThrown() {
        val p = profile()
        p["match"] = 1
        p["qdb"] = "x"
        p["mask_sets"] = mutableListOf<Any?>()
        p["nv_allowlist"] = linkedMapOf<String, Any?>()
        val m = map()
        m["rules"] = mutableListOf<Any?>(1, "x", linkedMapOf("id" to "r", "emit" to 5))

        val report = lint(listOf(p), listOf(m))

        assertThat(report.isClean).isFalse()
        assertThat(report.errors.map { it.pointer }).containsAtLeast("/match", "/qdb", "/mask_sets", "/nv_allowlist")
        assertThat(report.errorsFor(mapFile).map { it.pointer })
            .containsAtLeast("/rules/0", "/rules/1", "/rules/2/emit")
    }

    @Test
    fun errorsAreSortedAndDeterministic() {
        val p = profile()
        nvEntry(p).remove("revert")
        nvEntry(p).remove("applies")

        val first = lint(listOf(p))
        val second = lint(listOf(p))

        assertThat(first).isEqualTo(second)
        assertThat(first.errors.map { it.pointer }).isInOrder()
    }

    @Test
    fun aFileThatWasNotLintedIsNotAccepted() {
        val report = lint(listOf(profile()))

        assertThat(report.isAccepted(profileFile)).isTrue()
        assertThat(report.isAccepted("devices/unknown.json")).isFalse()
    }

    @Test
    fun aRejectedProfileDoesNotBlockAnotherProfile() {
        val bad = profile("phone-a")
        nvEntry(bad).remove("encoding")
        val good = profile("phone-b", model = "EX-2000")

        val report = lint(listOf(bad, good))

        assertThat(report.isAccepted("devices/phone-a.json")).isFalse()
        assertThat(report.acceptedFiles).containsExactly("devices/phone-b.json", mapFile).inOrder()
    }
}
