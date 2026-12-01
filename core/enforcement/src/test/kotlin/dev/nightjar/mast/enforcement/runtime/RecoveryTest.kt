package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.random.Random

/**
 * Start-up resolution of open transactions, and a "kill" inside apply or revert followed by a
 * restart. A kill is a [KillSignal] error that the runtime does not catch, so the code after the
 * kill point never runs, as with a process kill or a power loss.
 */
class RecoveryTest {

    // Resolution of one open record

    @Test
    fun `an open record whose value is the new value is committed`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.NEW))
        val record = open(rig, action)

        val outcome = rig.runtime.resolve(record, action)

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(rig.only().state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.only().readback).isEqualTo(Values.NEW)
    }

    @Test
    fun `an open record whose value is the previous value is aborted`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.PREV))
        val record = open(rig, action)

        val outcome = rig.runtime.resolve(record, action)

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(rig.only().abortReason).startsWith(EnforcementRuntime.INTERRUPTED)
        assertThat(action.calls).doesNotContain("apply")
    }

    @Test
    fun `an open record with any other value is reported failed interrupted and nothing is written back`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.OTHER))
        val record = open(rig, action)

        val outcome = rig.runtime.resolve(record, action)

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat(action.device.value).isEqualTo(Values.OTHER)
        assertThat(action.reverted).isEmpty()
        val stored = rig.only()
        assertThat(stored.state).isEqualTo(JournalState.FAILED)
        assertThat(stored.abortReason).isEqualTo("interrupted: actual=ff")
    }

    @Test
    fun `an open record whose value cannot be read stays open`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice().apply { readable = false })
        val record = open(rig, action)

        val outcome = rig.runtime.resolve(record, action)

        assertThat(outcome).isInstanceOf(TransactionOutcome.Unresolved::class.java)
        assertThat(rig.only().state).isEqualTo(JournalState.BEGUN)
    }

    @Test
    fun `a record that is not open or belongs to another action is left alone`() = runTest {
        val rig = Rig()
        val action = FakeAction(FakeDevice(Values.OTHER))
        val record = open(rig, action)
        val other = FakeAction(FakeDevice(Values.OTHER), featureId = "block_3g", id = "block_3g_action")

        assertThat(rig.runtime.resolve(record.copy(state = JournalState.FAILED), action))
            .isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(rig.runtime.resolve(record, other)).isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(rig.only().state).isEqualTo(JournalState.BEGUN)
        assertThat(action.device.value).isEqualTo(Values.OTHER)
    }

    // A kill inside the action, then a restart

    @Test
    fun `a kill inside apply leaves a journal that agrees with the device after restart`() =
        runTest {
            val scenarios = listOf(
                Scenario(applyMode = ApplyMode.KILL_BEFORE_WRITE),
                Scenario(applyMode = ApplyMode.KILL_AFTER_WRITE),
                Scenario(applyMode = ApplyMode.KILL_BEFORE_WRITE, risky = true),
                Scenario(applyMode = ApplyMode.KILL_AFTER_WRITE, risky = true),
            )
            for (scenario in scenarios) scenario.runAndCheck()
        }

    @Test
    fun `one hundred random runs all end with no open record`() = runTest {
        val random = Random(SEED)
        val modes = listOf(
            ApplyMode.WRITE,
            ApplyMode.KILL_BEFORE_WRITE,
            ApplyMode.KILL_AFTER_WRITE,
            ApplyMode.WRITE_OTHER,
        )
        repeat(RUNS) {
            Scenario(applyMode = modes.random(random), risky = random.nextBoolean()).runAndCheck()
        }
    }

    /** One run: the action mode, then a restart and the resolution. */
    private data class Scenario(
        val applyMode: ApplyMode = ApplyMode.WRITE,
        val risky: Boolean = false,
    ) {
        suspend fun runAndCheck() {
            val rig = Rig()
            val action = FakeAction(FakeDevice(), risky = risky).apply {
                applyMode = this@Scenario.applyMode
            }

            try {
                rig.runtime.execute(action.request())
            } catch (killed: KillSignal) {
                // The process is gone. Nothing after the kill point ran.
            }

            // Restart: the journal keeps only what reached its disk, a new runtime starts, and the
            // action works again.
            rig.journal.simulateRestart()
            val restarted = rig.newRuntime()
            for (record in rig.journal.unresolved()) restarted.resolve(record, action)

            val record = rig.only()
            val what = "scenario $this ended ${record.state} with the device at ${action.device.value}"
            assertWithMessage(what).that(record.state).isNotEqualTo(JournalState.BEGUN)
            when (record.state) {
                JournalState.COMMITTED -> assertWithMessage(what).that(action.device.value).isEqualTo(Values.NEW)
                JournalState.ABORTED, JournalState.REVERTED ->
                    assertWithMessage(what).that(action.device.value).isEqualTo(Values.PREV)
                // A failed change is reported. Nothing is written back, so the device keeps the value it has.
                JournalState.FAILED -> {
                    assertWithMessage(what).that(record.abortReason.orEmpty()).contains("actual=")
                    assertWithMessage(what).that(action.reverted).isEmpty()
                }
                JournalState.BEGUN -> Unit
            }
        }
    }

    private suspend fun open(rig: Rig, action: FakeAction, risky: Boolean = false): JournalRecord {
        val record = JournalRecord(
            txnId = TxnId(OPEN_TXN),
            featureId = action.featureId,
            actionId = action.meta.id,
            mechanism = FakeAction.MECHANISM,
            target = "block_2g/sim0",
            sim = SimSlot(0),
            prevValue = Values.PREV,
            newValue = Values.NEW,
            state = JournalState.BEGUN,
            trigger = "policy",
            risky = risky,
            begunMs = rig.clock.wallMs(),
        )
        assertThat(rig.journal.begin(record)).isTrue()
        return record
    }

    private companion object {
        const val OPEN_TXN: Long = 42L
        const val SEED: Int = 20_261_123
        const val RUNS: Int = 100
    }
}
