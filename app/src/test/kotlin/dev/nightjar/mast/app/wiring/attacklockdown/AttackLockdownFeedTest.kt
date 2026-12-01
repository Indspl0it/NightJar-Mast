package dev.nightjar.mast.app.wiring.attacklockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.onattack.AttackLockdownOutcome
import dev.nightjar.mast.policy.lockdown.onattack.AttackLockdownResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttackLockdownFeedTest {

    /** Test network 001-01 only. */
    private val cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256L)

    private fun incident(id: Long, open: Boolean = true) = Incident(
        id = IncidentId(id),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = setOf(SimSlot(0)),
        cells = listOf(cell),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = 1_000L,
        endEpochMs = 2_000L,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private fun opened(id: Long) = IncidentUpdate(incident(id), IncidentChange.OPENED)

    private val started = listOf(AttackLockdownResult(SimSlot(0), AttackLockdownOutcome.STARTED))

    private fun TestScope.launchFeed(feed: AttackLockdownFeed) = feed.start(backgroundScope).also { runCurrent() }

    @Test
    fun `opened and updated incidents go to the reaction, closed ones do not`() = runTest {
        val updates = MutableSharedFlow<IncidentUpdate>()
        val seen = mutableListOf<Long>()
        val feed = AttackLockdownFeed(updates = { updates }, onIncident = { seen += it.id.value; started }, resume = ResumeSignal())
        launchFeed(feed)

        updates.emit(opened(1L))
        updates.emit(IncidentUpdate(incident(2L), IncidentChange.UPDATED, Verdict.WORTH_A_LOOK))
        updates.emit(IncidentUpdate(incident(3L, open = false), IncidentChange.CLOSED, Verdict.LIKELY_ATTACK))
        runCurrent()

        assertThat(seen).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a reaction that waits for a call does not block the change stream`() = runTest {
        val updates = MutableSharedFlow<IncidentUpdate>()
        val callEnds = CompletableDeferred<Unit>()
        val seen = mutableListOf<Long>()
        val feed = AttackLockdownFeed(
            updates = { updates },
            onIncident = {
                if (it.id.value == 1L) callEnds.await()
                seen += it.id.value
                started
            },
            resume = ResumeSignal(),
        )
        launchFeed(feed)

        updates.emit(opened(1L))
        updates.emit(opened(2L))
        runCurrent()
        // The reader took both changes; the worker waits for the call on the first one.
        assertThat(seen).isEmpty()
        assertThat(feed.dropped).isEqualTo(0L)

        callEnds.complete(Unit)
        runCurrent()
        assertThat(seen).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a full queue drops new changes and counts them`() = runTest {
        val updates = MutableSharedFlow<IncidentUpdate>()
        val blocked = CompletableDeferred<Unit>()
        val feed = AttackLockdownFeed(updates = { updates }, onIncident = { blocked.await(); started }, resume = ResumeSignal())
        launchFeed(feed)

        // The worker takes the first change and waits. The queue holds the next ones, the rest are dropped.
        updates.emit(opened(1L))
        runCurrent()
        val extra = 5
        repeat(AttackLockdownFeed.QUEUE_CAPACITY + extra) { updates.emit(opened(it.toLong() + 2L)) }
        runCurrent()

        assertThat(feed.dropped).isEqualTo(extra.toLong())
    }

    @Test
    fun `a failing reaction is counted and the next change still runs`() = runTest {
        val updates = MutableSharedFlow<IncidentUpdate>()
        val seen = mutableListOf<Long>()
        val feed = AttackLockdownFeed(
            updates = { updates },
            onIncident = {
                if (it.id.value == 1L) throw IllegalStateException("synthetic controller failure")
                seen += it.id.value
                started
            },
            resume = ResumeSignal(),
        )
        launchFeed(feed)

        updates.emit(opened(1L))
        updates.emit(opened(2L))
        runCurrent()

        assertThat(seen).containsExactly(2L)
        assertThat(feed.failures).isEqualTo(1L)
    }

    @Test
    fun `a failed change stream is collected again only at the next resume event`() = runTest {
        var runs = 0
        val seen = mutableListOf<Long>()
        val stream: () -> Flow<IncidentUpdate> = {
            runs++
            val run = runs
            flow {
                if (run == 1) throw IllegalStateException("synthetic stream failure")
                emit(opened(7L))
                awaitCancellation()
            }
        }
        val resume = ResumeSignal()
        val feed = AttackLockdownFeed(updates = stream, onIncident = { seen += it.id.value; started }, resume = resume)
        launchFeed(feed)
        assertThat(runs).isEqualTo(1)
        assertThat(seen).isEmpty()

        // Time alone changes nothing: no timer collects the stream again.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(runs).isEqualTo(1)

        resume.fire()
        runCurrent()
        assertThat(runs).isEqualTo(2)
        assertThat(seen).containsExactly(7L)
        assertThat(feed.failures).isEqualTo(1L)
    }
}
