package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.LintFixtures
import dev.nightjar.mast.dal.registry.lint.LintRule
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.probe.checks.CapabilityProbe
import dev.nightjar.mast.dal.registry.probe.checks.ReadOnlyProbeCommands
import dev.nightjar.mast.dal.registry.probe.draft.J.a
import dev.nightjar.mast.dal.registry.probe.draft.J.b
import dev.nightjar.mast.dal.registry.probe.draft.J.n
import dev.nightjar.mast.dal.registry.probe.draft.J.o
import dev.nightjar.mast.dal.registry.probe.draft.J.s
import dev.nightjar.mast.dal.registry.probe.draft.J.texts
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ProbeDrafterTest {

    private val rig = DraftRig()

    private suspend fun draft(): Pair<DraftResult, JsonObject> {
        val result = rig.drafter().draftProfile()
        return result to J.parse(result.json)
    }

    @Test
    fun `the draft holds the match, chipset, backend, services and transports of the phone`() = runTest {
        val (result, doc) = draft()
        val profile = doc.o("profile")

        assertThat(doc.n("format")).isEqualTo(1L)
        assertThat(doc.s("kind")).isEqualTo(DraftProfileBuilder.KIND)
        assertThat(result.profileId).isEqualTo("testmaker-tm-1")
        assertThat(profile.s("profile")).isEqualTo("testmaker-tm-1")
        assertThat(profile.o("match").s("manufacturer")).isEqualTo(DraftFixtures.MANUFACTURER)
        assertThat(profile.o("match").a("model").texts()).containsExactly(DraftFixtures.MODEL)
        assertThat(profile.o("match").a("fingerprint_prefix").texts()).containsExactly("TestMaker/tm1_eea")
        assertThat(profile.s("chipset")).isEqualTo("qualcomm")
        assertThat(profile.s("backend")).isEqualTo("qualcomm")
        assertThat(profile.s("tier_hint")).isEqualTo("draft")
        assertThat(profile.o("transports").s("diag")).isEqualTo("qrtr")
        // The fake lists 4097 (DIAG), 21, 36 and 100. DIAG is a transport, not a hint.
        assertThat(profile.o("qrtr_services").members.keys).containsExactly("efs", "pdc", "svc_100").inOrder()
        assertThat(profile.o("qrtr_services").n("svc_100")).isEqualTo(100L)
    }

    @Test
    fun `the draft allows no write`() = runTest {
        val (_, doc) = draft()
        val profile = doc.o("profile")

        assertThat(profile.a("nv_allowlist").items).isEmpty()
    }

    @Test
    fun `the draft holds DIAG reachability, logs mode and the radio interface`() = runTest {
        val (_, doc) = draft()
        val probe = doc.o("probe")

        assertThat(probe.o("diag").b("reachable")).isTrue()
        assertThat(probe.o("diag").s("status")).isEqualTo("supported")
        assertThat(doc.o("profile").s("ota_logs")).isAnyOf("plaintext", "encrypted", "unknown")
        assertThat(probe.o("radio_interface").s("version")).isEqualTo("3.0")
        assertThat(probe.o("radio_interface").o("apis").members.keys)
            .containsExactly("cellularIdentifierDisclosure", "securityAlgorithmUpdate")
        assertThat(probe.a("checks").items).hasSize(14)
    }

    @Test
    fun `the draft holds the modem file tree by name only`() = runTest {
        val (_, doc) = draft()
        val tree = doc.o("probe").o("efs_tree")

        assertThat(tree.s("root")).isEqualTo("/nv/item_files")
        assertThat(tree.n("max_depth")).isEqualTo(4L)
        assertThat(tree.b("root_listed")).isTrue()
        val paths = tree.a("entries").items.map { (it as JsonObject).s("path") }
        assertThat(paths).contains("/nv/item_files/modem/lte/rrc/feature_x")
        assertThat(paths).doesNotContain("/nv/item_files/modem/lte/rrc/cap/deep")
        assertThat(rig.efsStore.callLog.methods().toSet()).containsExactly("list")
    }

    @Test
    fun `the draft holds the OEM RIL surface`() = runTest {
        val (_, doc) = draft()
        val ril = doc.o("probe").o("oem_ril")

        assertThat(ril.a("ril_services").texts()).contains("vendor.testmaker.hardware.radio.IRadioExt/slot1")
        assertThat(ril.a("oem_hook_interfaces").texts()).contains("org.codeaurora.internal.IExtTelephony")
        assertThat(ril.b("service_list_read")).isTrue()
    }

    @Test
    fun `the draft holds the known database with build id and digest`() = runTest {
        val (_, doc) = draft()
        val known = doc.o("probe").o("qdb").a("known").items.first() as JsonObject
        val qdb = doc.o("profile").o("qdb")

        assertThat(known.s("build_id")).isEqualTo(DraftFixtures.MODEM_BUILD)
        assertThat(known.s("sha256")).isEqualTo(LintFixtures.MAIN_SHA256)
        assertThat(qdb.s("f3_map")).isEqualTo(LintFixtures.MAP_ID)
        assertThat(qdb.s("path")).isEqualTo(DraftFixtures.QDB_PATH)
        val entry = qdb.a("qdbs").items.single() as JsonObject
        assertThat(entry.s("guid")).isEqualTo(LintFixtures.MAIN_GUID)
        assertThat(entry.s("role")).isEqualTo("main")
    }

    @Test
    fun `the profile part of a draft with a known F3 map lints with no error`() = runTest {
        val (result, doc) = draft()
        val profileText = DraftJson.write(doc.o("profile"))

        val report = ProfileLinter(LintFixtures.contract).lint(
            listOf(LintSource("devices/${result.profileId}.json", profileText)),
            listOf(LintFixtures.mapSource(LintFixtures.map())),
        )

        assertThat(report.errors).isEmpty()
    }

    @Test
    fun `without an F3 map the only lint findings are the database ones and the draft warns`() = runTest {
        rig.maps = emptyMap()
        rig.draftSources.qdb = null
        val (result, doc) = draft()
        val profileText = DraftJson.write(doc.o("profile"))

        val report = ProfileLinter(LintFixtures.contract).lint(
            listOf(LintSource("devices/${result.profileId}.json", profileText)),
            emptyList(),
        )

        assertThat(report.errors.map { it.rule }.toSet())
            .containsAnyOf(LintRule.MISSING_OR_WRONG_TYPE, LintRule.QDB_MAIN_ROLE)
        assertThat(report.errors.map { it.pointer }.all { it.startsWith("/qdb") }).isTrue()
        assertThat(result.warnings).containsAtLeast(DraftWarning.F3_MAP_MISSING, DraftWarning.QDB_IDENTITY_UNKNOWN)
    }

    @Test
    fun `the draft never writes or deletes a modem setting`() = runTest {
        draft()

        assertThat(rig.probeRig.nvStore.callLog.methods()).containsNoneOf("write", "delete")
        assertThat(rig.efsStore.callLog.methods()).containsNoneOf("write", "delete", "read")
        val sent = rig.probeRig.channel.commands()
        assertThat(sent.all { ReadOnlyProbeCommands.isAllowed(it) }).isTrue()
        assertThat(sent.filterIsInstance<ModemCommand.EfsRead>()).isEmpty()
    }

    @Test
    fun `a release build with a release-signed bridge is trusted`() = runTest {
        val (result, doc) = draft()

        assertThat(result.bridgeTrusted).isTrue()
        assertThat(doc.o("probe").o("bridge").b("trusted")).isTrue()
    }

    @Test
    fun `a release build with an unknown or debug-key bridge is not trusted`() = runTest {
        val bridges = listOf(
            null,
            BridgeIntegrity(true, true),
            BridgeIntegrity(false, false),
            BridgeIntegrity(null, false),
        )
        for (bridge in bridges) {
            rig.draftSources.bridge = bridge
            val (result, _) = draft()
            assertThat(result.bridgeTrusted).isFalse()
            assertThat(result.warnings).contains(DraftWarning.BRIDGE_NOT_TRUSTED)
        }
    }

    @Test
    fun `a debuggable build trusts any bridge`() = runTest {
        rig.draftSources.appDebuggable = true
        rig.draftSources.bridge = null

        assertThat(draft().first.bridgeTrusted).isTrue()
    }

    @Test
    fun `sources that fail or hang are recorded as unknown and the draft is still made`() = runTest {
        rig.draftSources.throwOn += listOf("serviceList", "qdbIdentity")
        rig.draftSources.hang += listOf("vintfHals", "bridgeIntegrity")
        rig.probeRig.sources.properties.remove(ProbeDrafter.PROP_MODEL)

        val (result, doc) = draft()

        assertThat(result.profileId).isEqualTo(DraftProfileBuilder.UNKNOWN_ID)
        assertThat(result.warnings).containsAtLeast(
            DraftWarning.MATCH_UNKNOWN,
            DraftWarning.OEM_RIL_UNREAD,
            DraftWarning.QDB_IDENTITY_UNKNOWN,
            DraftWarning.BRIDGE_NOT_TRUSTED,
        )
        assertThat(doc.o("probe").o("bridge").s("release_signed")).isNull()
    }

    @Test
    fun `a QRTR list that does not answer gives an unknown transport and a warning`() = runTest {
        rig.probeRig.sources.qrtr = null

        val (result, doc) = draft()

        assertThat(doc.o("profile").o("transports").s("diag")).isEqualTo("unknown")
        assertThat(doc.o("profile").o("qrtr_services").members).isEmpty()
        assertThat(result.warnings).contains(DraftWarning.QRTR_UNKNOWN)
    }

    @Test
    fun `a map lookup that throws gives no map`() = runTest {
        val result = rig.drafter { error("injected map failure") }.draftProfile()

        assertThat(result.warnings).contains(DraftWarning.F3_MAP_MISSING)
        assertThat(J.parse(result.json).o("profile").o("qdb").s("f3_map")).isNull()
    }

    @Test
    fun `a chipset that no modem backend supports gives the generic backend`() = runTest {
        rig.probeRig.sources.properties[CapabilityProbe.PROP_SOC_MANUFACTURER] = "Mediatek"

        val (result, doc) = draft()

        assertThat(doc.o("profile").s("chipset")).isEqualTo("mediatek")
        assertThat(doc.o("profile").s("backend")).isEqualTo("aosp")
        assertThat(result.warnings).contains(DraftWarning.CHIPSET_UNSUPPORTED)
    }

    @Test
    fun `the empty allow-list is always a warning`() = runTest {
        assertThat(draft().first.warnings).contains(DraftWarning.NV_ALLOWLIST_EMPTY)
    }
}
