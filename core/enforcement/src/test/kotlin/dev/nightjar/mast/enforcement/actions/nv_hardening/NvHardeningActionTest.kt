package dev.nightjar.mast.enforcement.actions.nv_hardening

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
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
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction.Companion.OFF
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction.Companion.ON
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction.Companion.PARTIAL
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NvHardeningActionTest {
    private val feature = NvHardeningAction.QCOM_FAKE_BTS_BARRING
    private val target = Target(feature, SimSlot.DEVICE)
    private val detect = "/nv/item_files/modem/test/detect_enabled"
    private val barring = "/nv/item_files/modem/test/barring_enabled"

    /** A modem file system behind a guarded writer: exact previous value, then read-back. */
    private class FakeBridgeStore(val files: MutableMap<String, ByteArray> = mutableMapOf()) : NvStore {
        data class Sent(val path: String, val bytes: ByteArray?, val expectPrev: ExpectPrev, val txn: TxnId)

        val sent = mutableListOf<Sent>()
        var beforeWrite: (String) -> Unit = {}
        var refuse: (String) -> ControlResult? = { null }
        var lieOnReadBack: Boolean = false
        var readFails: Boolean = false

        override val meta = PluginMeta("fake_nv", 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override fun allowList(): List<NvAllowListEntry> = emptyList()

        /** Paths whose reads fail. */
        val unreadable = mutableSetOf<String>()

        /** The number of next reads that fail, whatever the path. */
        var failNextReads: Int = 0

        override suspend fun read(path: String): NvReadResult = when {
            readFails || path in unreadable -> NvReadResult.Error("modem_timeout")
            failNextReads > 0 -> {
                failNextReads -= 1
                NvReadResult.Error("modem_timeout")
            }
            else -> files[path]?.let { NvReadResult.Present(it.copyOf()) } ?: NvReadResult.Absent
        }

        override suspend fun stat(path: String): NvStat? = null

        override suspend fun list(dir: String): List<NvEntry> = emptyList()

        override suspend fun write(path: String, bytes: ByteArray, expectPrev: ExpectPrev, txn: TxnId) =
            change(path, bytes, expectPrev, txn)

        override suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId) =
            change(path, null, expectPrev, txn)

        private fun change(path: String, bytes: ByteArray?, expectPrev: ExpectPrev, txn: TxnId): ControlResult {
            sent += Sent(path, bytes, expectPrev, txn)
            beforeWrite(path)
            refuse(path)?.let { return it }
            val current = files[path]
            val matches = when (expectPrev) {
                ExpectPrev.Absent -> current == null
                ExpectPrev.Any -> true
                is ExpectPrev.Value -> current != null && current.contentEquals(expectPrev.bytes)
                is ExpectPrev.Sha256 -> false
            }
            if (!matches) return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "refused_prev_mismatch")
            if (bytes == null) files.remove(path) else files[path] = bytes.copyOf()
            val readBack = if (lieOnReadBack) byteArrayOf(0x7F) else files[path]
            return ControlResult.Done(readBack)
        }
    }

    private class MemoryStore : NvHardeningMemoryStore {
        val states = mutableMapOf<String, NvHardeningState>()
        var failSave = false
        var unreadable = false

        override suspend fun load(featureId: String): NvHardeningState? =
            if (unreadable) null else states[featureId] ?: NvHardeningState()

        override suspend fun save(featureId: String, state: NvHardeningState): Boolean {
            if (failSave) return false
            states[featureId] = state
            return true
        }
    }

    private val nv = FakeBridgeStore(mutableMapOf(barring to byteArrayOf(0)))
    private val memory = MemoryStore()
    private var map: NvFeatureMap? = NvFeatureMap(
        "lab-qualcomm-test",
        mapOf(feature to listOf(NvFeatureItem(detect, "01"), NvFeatureItem(barring, "01"))),
    )
    private var txnCounter = 9_000L

    private fun action() = NvHardeningAction(
        featureId = feature,
        store = nv,
        features = NvFeatureMapSource { map },
        memory = memory,
        newTxn = { TxnId(++txnCounter) },
    )

    private fun request(action: NvHardeningAction, value: String) =
        EnforcementRequest(action, DesiredState(target, value, "test"), "policy")

    private fun plan(previous: String, next: String) =
        Plan(target, previous, previousAbsent = false, newValue = next, mechanism = NvHardeningAction.MECHANISM, risky = true)

    @Test
    fun turningOnWritesEachFileWithItsExactPreviousValue() = runTest {
        val rig = Rig()
        val action = action()

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.files[detect]).isEqualTo(byteArrayOf(1))
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(1))
        assertThat(nv.sent.map { it.path }).containsExactly(detect, barring).inOrder()
        assertThat(nv.sent[0].expectPrev).isEqualTo(ExpectPrev.Absent)
        assertThat(nv.sent[1].expectPrev).isEqualTo(ExpectPrev.Value(byteArrayOf(0)))
        assertThat(nv.sent.all { it.txn == rig.only().txnId }).isTrue()
        assertThat(rig.only().state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.only().mechanism).isEqualTo(NvHardeningAction.MECHANISM)
        assertThat(action.observe(target).value).isEqualTo(ON)
    }

    @Test
    fun aChangeOfAFeatureThatAnUpdateDroppedFromTheMapStillGoesBackFromTheSavedValues() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        val record = rig.only()
        // The update drops the feature from the map of this phone. Before the fix nothing could put the files back.
        map = NvFeatureMap("lab-qualcomm-test", emptyMap())

        assertThat(action.observe(target).value).isEqualTo(ON)
        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Unsupported)
        val result = action.revert(record)

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        // The file that was absent before the change is deleted, the other one gets its old value.
        assertThat(nv.files.containsKey(detect)).isFalse()
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun offOfAFeatureThatAnUpdateDroppedFromTheMapIsAJournalledChange() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        map = NvFeatureMap("lab-qualcomm-test", emptyMap())

        val off = rig.runtime.execute(request(action, OFF))
        // On is never written again for a feature that the map does not name.
        val on = rig.runtime.execute(request(action, ON))

        assertThat(off).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.files.containsKey(detect)).isFalse()
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        assertThat(on).isNotInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
    }

    @Test
    fun aFeatureThatTheMapDoesNotNameAndThatNightJarNeverChangedStaysAbsent() = runTest {
        map = NvFeatureMap("lab-qualcomm-test", emptyMap())

        assertThat(action().observe(target).known).isFalse()
        assertThat(action().preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Unsupported)
    }

    @Test
    fun aFileThatAlreadyHasItsOnValueIsNotWritten() = runTest {
        nv.files[detect] = byteArrayOf(1)
        Rig().runtime.execute(request(action(), ON))
        assertThat(nv.sent.map { it.path }).containsExactly(barring)
    }

    @Test
    fun aValueThatChangedAfterThePlanIsRefusedAsAPreviousValueMismatch() = runTest {
        val action = action()
        nv.files[detect] = byteArrayOf(1)
        nv.files[barring] = byteArrayOf(1)

        // The plan expects off, but the files are on now.
        val result = action.apply(plan(OFF, ON), TxnId(5))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(nv.sent).isEmpty()
    }

    @Test
    fun aRefusalOfTheGuardedWriterBeforeAnyWriteChangesNothing() = runTest {
        val rig = Rig()
        val action = action()
        // Another writer changes the first file between the read and the write.
        nv.beforeWrite = { path -> if (path == detect) nv.files[detect] = byteArrayOf(0) }

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        assertThat(nv.sent).hasSize(1)
        assertThat(memory.states[feature]?.held.orEmpty()).isEmpty()
    }

    @Test
    fun aReadBackThatDiffersIsReportedAsUncertainAndTheTransactionFails() = runTest {
        val rig = Rig()
        val action = action()
        nv.lieOnReadBack = true
        nv.files[detect] = byteArrayOf(0)

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        // The mismatch is reported. The runtime does not write the old value back.
        assertThat((outcome as TransactionOutcome.Failed).reason).startsWith("apply_uncertain")
        assertThat(rig.only().state).isEqualTo(JournalState.FAILED)
    }

    @Test
    fun aStopAfterTheFirstWriteIsReportedAndNotUndone() = runTest {
        val rig = Rig()
        val action = action()
        nv.refuse = { path -> if (path == barring) ControlResult.Failed("io_error") else null }

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        // The first file stays written and the second one is not. The runtime does not repair it.
        // The memory keeps the old values, so switching the feature off puts them back.
        assertThat(nv.files.containsKey(detect)).isTrue()
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        assertThat(action.observe(target).value).isEqualTo(PARTIAL)
    }

    @Test
    fun aRevertPutsBackTheValuesFromBeforeTheChange() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        val record = rig.only()

        val result = action.revert(record)

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(nv.files.containsKey(detect)).isFalse()
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        // The file that did not exist is removed again, expecting the value NightJar wrote.
        val delete = nv.sent.last { it.path == detect }
        assertThat(delete.bytes).isNull()
        assertThat(delete.expectPrev).isEqualTo(ExpectPrev.Value(byteArrayOf(1)))
        // A revert is its own change for the bridge log.
        assertThat(delete.txn).isNotEqualTo(record.txnId)
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun aRevertOfAValueThatChangedAgainIsRefused() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        // Both files changed outside NightJar after the change.
        nv.files[barring] = byteArrayOf(0)
        nv.files[detect] = byteArrayOf(0)

        val result = action.revert(rig.only())

        assertThat(result).isInstanceOf(RevertResult.Refused::class.java)
        assertThat((result as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test
    fun turningOffPutsBackTheHeldValuesAndOffWithoutAChangeDoesNothing() = runTest {
        val rig = Rig()
        val action = action()
        assertThat(action.plan(DesiredState(target, OFF, "test"), action.observe(target))).isEqualTo(PlanOutcome.NoChange)

        rig.runtime.execute(request(action, ON))
        val off = rig.runtime.execute(request(action, OFF))

        assertThat(off).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.files.containsKey(detect)).isFalse()
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(0))
        assertThat(memory.states[feature]?.held.orEmpty()).isEmpty()
    }

    @Test
    fun filesThatWereAlreadyOnAreNeverTurnedOff() = runTest {
        nv.files[detect] = byteArrayOf(1)
        nv.files[barring] = byteArrayOf(1)
        val action = action()
        assertThat(action.observe(target).value).isEqualTo(ON)
        assertThat(action.plan(DesiredState(target, OFF, "test"), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun aChangeRunsAtOnce() = runTest {
        val rig = Rig()
        val action = action()

        val outcome = rig.runtime.execute(request(action, ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.sent).hasSize(2)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun aRevertGoesStraightToTheAction() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        assertThat(action.revert(rig.only())).isInstanceOf(RevertResult.Reverted::class.java)
    }

    @Test
    fun aChangeNeedsNoDeviceProfileEntryToRun() = runTest {
        // The change is ready without any profile: only the IMEI ban of the bridge stops a write.
        assertThat(action().preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun aRevertWithFilesThatCannotBeReadPutsBackTheSavedValuesWithoutAnExpectedValue() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        val record = rig.only()
        nv.readFails = true

        val result = action.revert(record)

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        val delete = nv.sent.last { it.path == detect }
        assertThat(delete.bytes).isNull()
        assertThat(delete.expectPrev).isEqualTo(ExpectPrev.Any)
    }

    @Test
    fun theAppHasNoPathBanAndPassesTheNeverTouchRefusalOfTheBridgeThrough() = runTest {
        val imei = "/nv/num/550"
        map = NvFeatureMap("lab-qualcomm-test", mapOf(feature to listOf(NvFeatureItem(imei, "01"))))
        nv.files[imei] = byteArrayOf(0)
        nv.refuse = { path -> if (path == imei) ControlResult.Refused(RefuseReason.NEVER_TOUCH, "refused_never_touch") else null }
        val action = action()

        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
        val result = action.apply(plan(OFF, ON), TxnId(5))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.NEVER_TOUCH)
        assertThat(nv.sent.single().path).isEqualTo(imei)
        assertThat(nv.files[imei]).isEqualTo(byteArrayOf(0))
    }

    @Test
    fun aDeviceWithoutMapDataOrWithoutAStoreIsNotSupported() = runTest {
        map = NvFeatureMap("lab-qualcomm-test", emptyMap())
        val action = action()
        assertThat(action.observe(target).known).isFalse()
        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Unsupported)

        val noStore = NvHardeningAction(
            feature, null, NvFeatureMapSource { map },
            memory, { TxnId(1) },
        )
        assertThat(noStore.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Unsupported)
    }

    @Test
    fun aFileThatCannotBeReadMakesTheValueUnknown() = runTest {
        nv.readFails = true
        val action = action()
        assertThat(action.observe(target).known).isFalse()
        // The old values cannot be read, so the change runs with no old value: every file is
        // written without an expected old value. The read-back stays unknown, so it is not a commit.
        assertThat(Rig().runtime.execute(request(action, ON))).isNotInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(nv.sent.map { it.path }).containsExactly(detect, barring).inOrder()
        assertThat(nv.sent.map { it.expectPrev }).containsExactly(ExpectPrev.Any, ExpectPrev.Any)
        assertThat(nv.files[detect]).isEqualTo(byteArrayOf(1))
    }

    @Test
    fun anUnreadableFileIsWrittenWithoutAnOldValueAndTheResultSaysNotSaved() = runTest {
        nv.unreadable += detect
        val unknownPlan = Plan(
            target,
            previousValue = null,
            previousAbsent = false,
            newValue = ON,
            mechanism = NvHardeningAction.MECHANISM,
            risky = true,
            previousUnknown = true,
        )

        val result = action().apply(unknownPlan, TxnId(5))

        assertThat(result).isEqualTo(ApplyResult.Applied(readBack = null, oldValueNotSaved = true))
        assertThat(nv.sent.first { it.path == detect }.expectPrev).isEqualTo(ExpectPrev.Any)
        assertThat(nv.sent.first { it.path == barring }.expectPrev).isEqualTo(ExpectPrev.Value(byteArrayOf(0)))
        // Only the known old value is held for a later switch-off.
        assertThat(memory.states[feature]?.held).containsExactly(barring, "00")
    }

    @Test
    fun oneFailedOldValueReadStillAppliesAndReportsTheOldValueNotSaved() = runTest {
        val rig = Rig()
        nv.failNextReads = 1

        val outcome = rig.runtime.execute(request(action(), ON))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat((outcome as TransactionOutcome.Committed).oldValueNotSaved).isTrue()
        assertThat(nv.files[detect]).isEqualTo(byteArrayOf(1))
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(1))
    }

    @Test
    fun aMemoryThatCannotBeSavedStillChangesAndSaysTheOldValuesWereNotSaved() = runTest {
        memory.failSave = true
        val result = action().apply(plan(OFF, ON), TxnId(5))
        assertThat(result).isEqualTo(ApplyResult.Applied(readBack = null, oldValueNotSaved = true))
        assertThat(nv.files[detect]).isEqualTo(byteArrayOf(1))
        assertThat(nv.files[barring]).isEqualTo(byteArrayOf(1))
    }

    @Test
    fun aMemoryThatCannotBeReadCountsAsEmptyAndTheChangeApplies() = runTest {
        memory.unreadable = true
        val action = action()
        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(OFF, ON), TxnId(5))).isEqualTo(ApplyResult.Applied(readBack = null))
        assertThat(nv.files[detect]).isEqualTo(byteArrayOf(1))
    }

    @Test
    fun aRevertWithAMemoryThatCannotBeReadHasNothingToRevert() = runTest {
        val rig = Rig()
        val action = action()
        rig.runtime.execute(request(action, ON))
        memory.unreadable = true
        assertThat(action.revert(rig.only())).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun theValueIsPartialWhileOnlySomeChangedFilesAreOn() {
        val items = listOf(NvFeatureItem(detect, "01"), NvFeatureItem(barring, "01"))
        val values = mapOf(detect to "01", barring to "00")
        assertThat(NvHardeningAction.valueOf(items, values, held = mapOf(detect to null))).isEqualTo(PARTIAL)
        assertThat(NvHardeningAction.valueOf(items, values, held = emptyMap())).isEqualTo(OFF)
        assertThat(NvHardeningAction.valueOf(items, mapOf(detect to "01", barring to "01"), mapOf(detect to null))).isEqualTo(ON)
    }

    @Test
    fun onlyOnAndOffAreEncoded() {
        assertThat(NvHardeningAction.encode("on")).isEqualTo(ON)
        assertThat(NvHardeningAction.encode("off")).isEqualTo(OFF)
        assertThat(NvHardeningAction.encode("suggest")).isNull()
    }
}
