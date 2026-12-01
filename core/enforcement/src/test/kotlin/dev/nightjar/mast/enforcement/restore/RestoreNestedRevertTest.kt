package dev.nightjar.mast.enforcement.restore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuardModule
import dev.nightjar.mast.enforcement.actions.block_2g.VolteGuardAction
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test

/**
 * The revert of the 2G block puts VoLTE back through the voice guard. That revert runs inside
 * Restore everything and inside the service-lost put-back, which hold the restore run lock. The
 * put-back of VoLTE must not take that lock again: on the old code it waited for the run that
 * waited for it, and every test here timed out (the revert timeout is set longer than the test
 * deadline, so the old code hangs instead of failing late).
 */
class RestoreNestedRevertTest {
    private val rig = Rig()
    private val log = FakeLog()
    private val locks = TargetLocks()
    private val config = ReverterConfig(revertTimeoutMs = 60_000L, observeTimeoutMs = 3_000L)

    private val volte = MechanismAction(
        FakeAction(FakeDevice(), featureId = "voice_guard", id = "voice_guard_action"),
        VolteGuardAction.MECHANISM,
    )
    private val radio = NestingAction(FakeAction(FakeDevice(), featureId = "block_2g", id = "block_2g_action"))

    private val restore = RestoreEverything(
        journal = rig.journal,
        actions = setOf(volte, radio),
        pause = EnforcementPause { true },
        log = log,
        reverter = JournalReverter(rig.journal, rig.clock, log, config, targetLocks = locks),
    )

    init {
        // The production put-back of the voice guard, as the module binds it.
        val volteRestore = VoiceGuardModule.volteRestore { restore }
        radio.onRevert = { record -> volteRestore(record.sim?.index ?: -1) }
    }

    @Test
    fun `restore everything with 2G blocked puts VoLTE back without waiting for its own run`() = runTest {
        commitOn(volte, sim = 1)
        commitOn(radio, sim = 1)

        val result = withTimeoutOrNull(DEADLINE_MS) { restore.restore() }

        assertThat(result).isNotNull()
        checkNotNull(result)
        assertThat(result.complete).isTrue()
        assertThat(result.items.map { it.status.succeeded }.toSet()).containsExactly(true)
        assertThat(radio.nestedResults).containsExactly(true)
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
        assertThat(volte.inner.device.value).isEqualTo(Values.PREV)
        // VoLTE went back once, inside the revert of the 2G block, never a second time.
        assertThat(volte.inner.reverted).hasSize(1)
    }

    @Test
    fun `the service lost put-back of one SIM puts VoLTE back without waiting for its own run`() = runTest {
        commitOn(volte, sim = 1)
        commitOn(radio, sim = 1)

        val items = withTimeoutOrNull(DEADLINE_MS) {
            restore.restoreSim(SimSlot(1), setOf(FakeAction.MECHANISM))
        }

        assertThat(items).isNotNull()
        checkNotNull(items)
        assertThat(items.single().status).isEqualTo(RestoreStatus.REVERTED)
        assertThat(radio.nestedResults).containsExactly(true)
        assertThat(volte.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a VoLTE put-back does not wait for a restore run of another SIM`() = runTest {
        commitOn(volte, sim = 1)
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // A second action whose revert holds a restore run open while the guard puts VoLTE back.
        val holder = NestingAction(FakeAction(FakeDevice(), featureId = "other", id = "other_action"))
        holder.onRevert = {
            running.complete(Unit)
            release.await()
            true
        }
        commitOn(holder, sim = 0)
        val withHolder = RestoreEverything(
            journal = rig.journal,
            actions = setOf(volte, holder),
            pause = EnforcementPause { true },
            log = log,
            reverter = JournalReverter(rig.journal, rig.clock, log, config, targetLocks = locks),
        )
        val run = async { withHolder.restoreSim(SimSlot(0), setOf(FakeAction.MECHANISM)) }
        running.await()

        val back = withTimeoutOrNull(DEADLINE_MS) { VoiceGuardModule.volteRestore { withHolder }(1) }

        assertThat(back).isTrue()
        assertThat(volte.inner.device.value).isEqualTo(Values.PREV)
        release.complete(Unit)
        assertThat(run.await().single().status).isEqualTo(RestoreStatus.REVERTED)
    }

    @Test
    fun `a VoLTE put-back with an unreadable journal reports failure, never a clean slot`() = runTest {
        val broken = object : JournalStore by rig.journal {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> =
                throw java.io.IOException("synthetic")
        }
        val unreadable = RestoreEverything(
            journal = broken,
            actions = setOf(volte),
            pause = EnforcementPause { true },
            log = log,
            reverter = JournalReverter(broken, rig.clock, log, config, targetLocks = locks),
        )

        val back = VoiceGuardModule.volteRestore { unreadable }(1)

        assertThat(back).isFalse()
        // The public per-SIM put-back still answers with an empty list.
        assertThat(unreadable.restoreSim(SimSlot(1), setOf(VolteGuardAction.MECHANISM))).isEmpty()
    }

    @Test
    fun `a VoLTE put-back with nothing open reports a clean slot`() = runTest {
        assertThat(VoiceGuardModule.volteRestore { restore }(1)).isTrue()
    }

    private suspend fun commitOn(action: ActionPlugin, sim: Int) {
        val inner = (action as? MechanismAction)?.inner ?: (action as NestingAction).inner
        val outcome = rig.runtime.execute(EnforcementRequest(action, inner.desired(Values.NEW, sim), "policy"))
        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
    }

    /** [inner] with every plan made through [mechanism]. */
    private class MechanismAction(val inner: FakeAction, private val mechanism: String) : ActionPlugin by inner {
        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, mechanism)
    }

    /** [inner] whose revert then runs [onRevert], like the 2G block that then calls the voice guard. */
    private class NestingAction(val inner: FakeAction) : ActionPlugin by inner {
        var onRevert: (suspend (JournalRecord) -> Boolean)? = null
        val nestedResults = mutableListOf<Boolean>()

        override suspend fun revert(record: JournalRecord): RevertResult {
            val result = inner.revert(record)
            onRevert?.let { nestedResults += it(record) }
            return result
        }
    }

    private companion object {
        /** Shorter than the revert timeout, so the old code hangs past it. */
        const val DEADLINE_MS: Long = 5_000L
    }
}
