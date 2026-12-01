package dev.nightjar.mast.enforcement.actions.redirection_hardening

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureItem
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMap
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapDecoder
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapSource
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction.Companion.OFF
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction.Companion.ON
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningMemoryStore
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningState
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File

/**
 * The redirection hardening feature runs on the shared modem setting action: the device feature
 * map names the knobs and their values, and the action writes, reads back, journals and reverts
 * them. These tests use two candidate knobs from the research table on a lab profile, and check
 * that no bundled device map offers a knob that the research table has not validated.
 */
class RedirectionHardeningActionTest {
    private val feature = NvHardeningAction.REDIRECTION_HARDENING
    private val target = Target(feature, SimSlot.DEVICE)
    private val blindRedirect = "/nv/item_files/modem/geran/grr/g2l_blind_redir_control"
    private val mismatchBar = "/nv/item_files/modem/nr5g/RRC/csp_resel_plmn_mismatch_bar_cell"

    /** A modem file system behind a guarded writer: exact previous value, then read-back. */
    private class FakeBridgeStore(val files: MutableMap<String, ByteArray> = mutableMapOf()) : NvStore {
        data class Sent(val path: String, val bytes: ByteArray?, val expectPrev: ExpectPrev, val txn: TxnId)

        val sent = mutableListOf<Sent>()
        var lieOnReadBack: Boolean = false

        override val meta = PluginMeta("fake_nv", 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override fun allowList(): List<NvAllowListEntry> = emptyList()

        override suspend fun read(path: String): NvReadResult =
            files[path]?.let { NvReadResult.Present(it.copyOf()) } ?: NvReadResult.Absent

        override suspend fun stat(path: String): NvStat? = null

        override suspend fun list(dir: String): List<NvEntry> = emptyList()

        override suspend fun write(path: String, bytes: ByteArray, expectPrev: ExpectPrev, txn: TxnId) =
            change(path, bytes, expectPrev, txn)

        override suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId) =
            change(path, null, expectPrev, txn)

        private fun change(path: String, bytes: ByteArray?, expectPrev: ExpectPrev, txn: TxnId): ControlResult {
            sent += Sent(path, bytes, expectPrev, txn)
            val current = files[path]
            val matches = when (expectPrev) {
                ExpectPrev.Absent -> current == null
                ExpectPrev.Any -> true
                is ExpectPrev.Value -> current != null && current.contentEquals(expectPrev.bytes)
                is ExpectPrev.Sha256 -> false
            }
            if (!matches) return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "refused_prev_mismatch")
            if (bytes == null) files.remove(path) else files[path] = bytes.copyOf()
            return ControlResult.Done(if (lieOnReadBack) byteArrayOf(0x7F) else files[path])
        }
    }

    private class MemoryStore : NvHardeningMemoryStore {
        val states = mutableMapOf<String, NvHardeningState>()

        override suspend fun load(featureId: String): NvHardeningState = states[featureId] ?: NvHardeningState()

        override suspend fun save(featureId: String, state: NvHardeningState): Boolean {
            states[featureId] = state
            return true
        }
    }

    // The blind redirect file is absent (the modem default); the cell bar file has the carrier value 0.
    private val nv = FakeBridgeStore(mutableMapOf(mismatchBar to byteArrayOf(0x07, 0x00)))
    private val memory = MemoryStore()
    private val map = NvFeatureMap(
        LAB_PROFILE,
        mapOf(feature to listOf(NvFeatureItem(blindRedirect, "0701"), NvFeatureItem(mismatchBar, "0701"))),
    )
    private var txnCounter = 4_000L

    private fun action(features: NvFeatureMap? = map) = NvHardeningAction(
        featureId = feature,
        store = nv,
        features = NvFeatureMapSource { features },
        memory = memory,
        newTxn = { TxnId(++txnCounter) },
    )

    private fun request(action: NvHardeningAction, value: String) =
        EnforcementRequest(action, DesiredState(target, value, "test"), "policy")

    private fun plan() = Plan(target, OFF, previousAbsent = false, newValue = ON, mechanism = NvHardeningAction.MECHANISM, risky = true)

    @Test
    fun aDeviceMapWithoutTheFeatureMakesTheKnobsUnsupported() = runTest {
        val action = action(NvFeatureMap(LAB_PROFILE, emptyMap()))
        assertThat(action.observe(target).known).isFalse()
        assertThat(action.preflight(plan())).isEqualTo(PreflightResult.Unsupported)
        assertThat(nv.sent).isEmpty()
    }

    @Test
    fun noBundledDeviceMapOffersAKnobThatTheResearchHasNotValidated() {
        val knobs = research().getValue("knobs").jsonArray.map { it.jsonObject }
        val validated = knobs.filter { it.getValue("validated").jsonPrimitive.boolean }
            .mapTo(HashSet()) { it.getValue("path").jsonPrimitive.content }
        val maps = checkNotNull(repoFile("profiles/src/main/assets/nvfeatures")).listFiles { f -> f.extension == "json" }
        assertThat(maps).isNotEmpty()
        for (file in checkNotNull(maps)) {
            val decoded = checkNotNull(NvFeatureMapDecoder.decode(file.readText(), file.nameWithoutExtension)) { file.name }
            val offered = decoded.items(feature).map { it.path }
            assertThat(validated).containsAtLeastElementsIn(offered)
        }
    }

    @Test
    fun theFeatureStaysUnavailableAndOffAtEveryLevelUntilAKnobIsValidated() {
        val knobs = research().getValue("knobs").jsonArray.map { it.jsonObject }
        assertThat(knobs.none { it.getValue("validated").jsonPrimitive.boolean }).isTrue()
        val descriptor = File("src/main/assets/actions/$feature.yaml").readLines()
        assertThat(descriptor).contains("status: design")
        assertThat(descriptor.filter { it.trim().matches(Regex("""(watch|guard|lockdown): .*""")) })
            .containsExactly("  watch: \"off\"", "  guard: \"off\"", "  lockdown: \"off\"")
    }

    @Test
    fun turningOnWritesEachKnobReadsItBackAndJournalsIt() = runTest {
        val rig = Rig()
        val action = action()

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.files[blindRedirect]).isEqualTo(byteArrayOf(0x07, 0x01))
        assertThat(nv.files[mismatchBar]).isEqualTo(byteArrayOf(0x07, 0x01))
        assertThat(nv.sent.map { it.expectPrev })
            .containsExactly(ExpectPrev.Absent, ExpectPrev.Value(byteArrayOf(0x07, 0x00))).inOrder()
        assertThat(rig.only().state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.only().mechanism).isEqualTo(NvHardeningAction.MECHANISM)
        assertThat(action.observe(target).value).isEqualTo(ON)
    }

    @Test
    fun aReadBackThatDiffersIsReportedAsUncertainAndTheTransactionFails() = runTest {
        val rig = Rig()
        nv.lieOnReadBack = true

        val outcome = rig.runtime.execute(request(action(), ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        // The writer's own read-back differed, so the apply is uncertain and the files are read again.
        assertThat((outcome as TransactionOutcome.Failed).reason).startsWith("apply_uncertain")
        assertThat(rig.only().state).isEqualTo(JournalState.FAILED)
    }

    @Test
    fun aRevertPutsBackTheExactPriorStateAlsoForAFileThatWasAbsent() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))

        assertThat(action.revert(rig.only())).isInstanceOf(RevertResult.Reverted::class.java)

        assertThat(nv.files.containsKey(blindRedirect)).isFalse()
        assertThat(nv.files[mismatchBar]).isEqualTo(byteArrayOf(0x07, 0x00))
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun aKnobThatTheModemPutBackIsSeenAndPlannedAgain() = runTest {
        val action = action()
        Rig().runtime.execute(request(action, ON))
        // An update or a new carrier configuration puts one knob back to its carrier value.
        nv.files[mismatchBar] = byteArrayOf(0x07, 0x00)

        val actual = action.observe(target)

        assertThat(actual.value).isNotEqualTo(ON)
        assertThat(action.plan(DesiredState(target, ON, "test"), actual)).isInstanceOf(PlanOutcome.Change::class.java)
    }

    private fun research(): JsonObject {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(RESEARCH)) { "missing $RESEARCH" }
        return Json.parseToJsonElement(stream.bufferedReader().use { it.readText() }).jsonObject
    }

    private fun repoFile(relative: String): File? {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            File(dir, relative).takeIf { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        return null
    }

    private companion object {
        const val LAB_PROFILE = "lab-qualcomm-test"
        const val RESEARCH = "actions/redirection_hardening/knob_semantics.json"
    }
}
