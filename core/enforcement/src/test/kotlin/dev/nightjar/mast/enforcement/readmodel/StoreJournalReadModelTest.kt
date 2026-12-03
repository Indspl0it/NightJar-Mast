package dev.nightjar.mast.enforcement.readmodel

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.core.api.read.fakes.FakeJournalReadModel
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val AVOID = "avoid_cell"

/** Writes [record] to the store the way the runtime does: begin, then move to its state. */
internal suspend fun FakeJournalStore.add(record: JournalRecord) {
    check(begin(record.copy(state = JournalState.BEGUN, committedMs = null, readback = null, abortReason = null, revertedMs = null)))
    when (record.state) {
        JournalState.BEGUN -> Unit
        JournalState.COMMITTED -> transition(record.txnId, JournalState.COMMITTED, record.committedMs ?: record.begunMs, record.readback)
        JournalState.FAILED -> transition(record.txnId, JournalState.FAILED, record.begunMs, record.readback, record.abortReason)
        JournalState.ABORTED -> transition(record.txnId, JournalState.ABORTED, record.begunMs, null, record.abortReason)
        JournalState.REVERTED -> {
            transition(record.txnId, JournalState.COMMITTED, record.committedMs ?: record.begunMs, record.readback)
            transition(record.txnId, JournalState.REVERTED, record.revertedMs ?: record.begunMs, null)
        }
    }
}

private class FakeReadback(
    var sims: List<SimSlot> = listOf(SimSlot(0)),
    var reads: Map<SimSlot, () -> SimReadback> = emptyMap(),
    var simsFail: Boolean = false,
) : RadioReadback {
    val changeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val readCount = AtomicLong()
    override val changes: Flow<Unit> = changeEvents

    override suspend fun sims(): List<SimSlot> {
        if (simsFail) error("no phone service")
        return sims
    }

    override suspend fun read(sim: SimSlot): SimReadback {
        readCount.incrementAndGet()
        return reads[sim]?.invoke() ?: SimReadback(sim)
    }
}

class StoreJournalReadModelTest {
    private val store = FakeJournalStore()
    private val context = MutableStateFlow(JournalContext())
    private val readback = FakeReadback()
    private val clock = AtomicLong(50_000L)

    private fun model() = StoreJournalReadModel(
        journal = store,
        context = JournalContextSource { context },
        radio = readback,
        clock = { clock.getAndIncrement() },
        avoidFeatureIds = setOf(AVOID),
    )

    @Test
    fun `live changes follow the journal`() = runTest {
        val model = model()
        assertThat(model.appliedNow().first()).isEmpty()

        store.add(journalRecord(1))
        assertThat(model.appliedNow().first().single().state).isEqualTo(AppliedState.APPLIED)

        store.add(journalRecord(2, state = JournalState.COMMITTED, revertOf = 1, prev = "01", next = "00"))
        store.transition(journalRecord(1).txnId, JournalState.REVERTED, 3_000L)
        assertThat(model.appliedNow().first()).isEmpty()
    }

    @Test
    fun `live changes follow the context`() = runTest {
        store.add(journalRecord(1))
        val model = model()

        model.appliedNow().test {
            assertThat(awaitItem().single().state).isEqualTo(AppliedState.APPLIED)
            context.value = JournalContext(held = listOf(HeldChange("block_2g", null, HeldReason.WAITING_FOR_HOOK, 9L)))
            assertThat(awaitItem().single().heldReason).isEqualTo(HeldReason.WAITING_FOR_HOOK)
            context.value = JournalContext()
            assertThat(awaitItem().single().state).isEqualTo(AppliedState.APPLIED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an unchanged context gives no new value`() = runTest {
        store.add(journalRecord(1))
        val model = model()

        model.appliedNow().test {
            awaitItem()
            context.value = JournalContext(modemStartedMs = 5L)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the change log has attribution, a restorable count and the limit`() = runTest {
        store.add(journalRecord(1, trigger = "user", begunMs = 1_000L))
        store.add(journalRecord(2, feature = "b", trigger = "place:Office", begunMs = 2_000L))
        store.add(journalRecord(3, feature = "c", trigger = "source:overlay:incident:5:f:all", begunMs = 3_000L))
        store.add(journalRecord(4, feature = "d", state = JournalState.FAILED, trigger = "level", begunMs = 4_000L, abortReason = "x"))

        val log = model().changeLog(3).first()

        assertThat(log.entries.map { it.featureId }).containsExactly("d", "c", "b").inOrder()
        assertThat(log.entries.map { it.source }).containsExactly(ChangeSource.LEVEL, ChangeSource.ATTACK, ChangeSource.RULE).inOrder()
        assertThat(log.entries[2].sourceDetail).isEqualTo("Office")
        assertThat(log.revertibleCount).isEqualTo(3)
    }

    @Test
    fun `a call holds a change in flight in the log and in the rows`() = runTest {
        store.add(journalRecord(1, state = JournalState.BEGUN))
        context.value = JournalContext(callActive = true)
        val model = model()

        assertThat(model.appliedNow().first().single().heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
        assertThat(model.changeLog(10).first().entries.single().heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
        context.value = JournalContext()
        assertThat(model.appliedNow().first()).isEmpty()
    }

    @Test
    fun `a skipped change during a call is held in the log`() = runTest {
        store.add(journalRecord(1, state = JournalState.ABORTED, abortReason = CallContext.NO_CHANGE_DURING_CALL))

        val entry = model().changeLog(10).first().entries.single()

        assertThat(entry.heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
    }

    @Test
    fun `changes in a span come oldest first`() = runTest {
        store.add(journalRecord(1, begunMs = 1_000L))
        store.add(journalRecord(2, feature = "b", begunMs = 2_000L))
        store.add(journalRecord(3, feature = "c", begunMs = 3_000L))

        val inSpan = model().changesIn(TimeSpan(1_500L, 3_500L)).first()

        assertThat(inSpan.map { it.featureId }).containsExactly("b", "c").inOrder()
    }

    @Test
    fun `the last changes of one feature are newest first and capped`() = runTest {
        store.add(journalRecord(1, begunMs = 1_000L))
        store.add(journalRecord(2, feature = "b", begunMs = 2_000L))
        store.add(journalRecord(3, begunMs = 3_000L, sim = SimSlot(1)))
        store.add(journalRecord(4, begunMs = 4_000L))

        val last = model().lastChangesOf("block_2g", 2).first()

        assertThat(last.map { it.txnId?.value }).containsExactly(4L, 3L).inOrder()
    }

    @Test
    fun `a journal read that fails does not end the flow and the next change reads again`() = runTest {
        store.add(journalRecord(1))
        val failing = AtomicBoolean(true)
        val journal = object : JournalStore by store {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
                if (failing.get()) throw IllegalStateException("disk")
                return store.newestFirst(limit, before)
            }
        }
        val changes = MutableSharedFlow<Unit>(replay = 1)
        val model = StoreJournalReadModel(
            journal = journal,
            context = JournalContextSource { context },
            radio = readback,
            clock = { clock.getAndIncrement() },
            journalChanges = changes,
        )
        changes.emit(Unit)

        model.appliedNow().test {
            expectNoEvents()
            failing.set(false)
            changes.emit(Unit)
            assertThat(awaitItem().single().state).isEqualTo(AppliedState.APPLIED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a call held change shows as held with no journal record`() = runTest {
        context.value = JournalContext(held = listOf(HeldChange("block_2g", SimSlot(0), HeldReason.CALL_ACTIVE, 7_000L)))

        val row = model().appliedNow().first().single()

        assertThat(row.heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
        assertThat(row.sim).isEqualTo(SimSlot(0))
        assertThat(row.txnId).isNull()
    }

    @Test
    fun `a bad argument throws at the call before a flow exists`() {
        val model = model()

        assertThrows(IllegalArgumentException::class.java) { model.changeLog(0) }
        assertThrows(IllegalArgumentException::class.java) { model.lastChangesOf("block_2g", 0) }
        assertThrows(IllegalArgumentException::class.java) { model.lastChangesOf(" ", 5) }
    }

    @Test
    fun `the real model and the fake agree on a recorded journal`() = runTest {
        store.add(journalRecord(1, begunMs = 1_000L, trigger = "user"))
        store.add(journalRecord(2, feature = "b", sim = SimSlot(1), begunMs = 2_000L, trigger = "source:overlay:place"))
        store.add(journalRecord(3, feature = "c", begunMs = 3_000L, state = JournalState.FAILED, abortReason = "readback_mismatch"))
        store.add(journalRecord(4, feature = "d", begunMs = 4_000L, state = JournalState.REVERTED))
        store.add(journalRecord(5, feature = "d", begunMs = 5_000L, revertOf = 4, prev = "01", next = "00", trigger = "restore_all"))
        store.add(journalRecord(6, feature = "e", begunMs = 6_000L, state = JournalState.ABORTED, abortReason = CallContext.NO_CHANGE_DURING_CALL))
        store.add(journalRecord(7, feature = "f", sim = SimSlot.DEVICE, begunMs = 7_000L, trigger = "source:overlay:incident:5:f:all"))
        store.add(journalRecord(8, feature = "g", begunMs = 8_000L, trigger = "research"))
        context.value = JournalContext(held = listOf(HeldChange("b", null, HeldReason.WAITING_FOR_HOOK, 8_500L)))
        val real = model()

        val rows = real.appliedNow().first()
        val allowed = real.allowedNow().first()
        val entries = real.changeLog(500).first().entries
        val fake = FakeJournalReadModel(applied = rows, allowed = allowed, log = entries)

        assertThat(rows.map { it.featureId }).containsExactly("f", "c", "b", "block_2g").inOrder()
        assertThat(rows.first { it.featureId == "b" }.heldReason).isEqualTo(HeldReason.WAITING_FOR_HOOK)
        assertThat(fake.appliedNow().first()).isEqualTo(rows)
        assertThat(fake.allowedNow().first()).isEqualTo(allowed)
        assertThat(fake.changeLog(500).first()).isEqualTo(real.changeLog(500).first())
        assertThat(fake.changeLog(2).first()).isEqualTo(real.changeLog(2).first())
        val span = TimeSpan(2_000L, 7_000L)
        assertThat(fake.changesIn(span).first()).isEqualTo(real.changesIn(span).first())
        assertThat(fake.lastChangesOf("d", 5).first()).isEqualTo(real.lastChangesOf("d", 5).first())
        assertThat(fake.lastChangesOf("block_2g", 1).first()).isEqualTo(real.lastChangesOf("block_2g", 1).first())
    }

    @Test
    fun `the matrix maps the masks of each SIM and the read-back values`() = runTest {
        readback.sims = listOf(SimSlot(1), SimSlot.DEVICE, SimSlot(0), SimSlot(1))
        store.add(journalRecord(1, feature = AVOID, sim = SimSlot(0)))
        store.add(journalRecord(2, feature = AVOID, sim = SimSlot(1)))
        store.add(journalRecord(3, feature = AVOID, sim = SimSlot(1), state = JournalState.FAILED, abortReason = "x"))
        readback.reads = mapOf(
            SimSlot(0) to {
                SimReadback(
                    SimSlot(0),
                    generations = RadioGenerations.allowedBy(NetworkTypeBits.NR or NetworkTypeBits.LTE or NetworkTypeBits.UMTS),
                    requireEncryption = true,
                    wifiCalling = WifiCallingMode.OFF,
                )
            },
            SimSlot(1) to { SimReadback(SimSlot(1)) },
        )

        val allowed = model().allowedNow().first()

        assertThat(allowed.rows.map { it.sim.index }).containsExactly(0, 1).inOrder()
        val first = allowed.rows[0]
        assertThat(first.stateOf(RadioGeneration.G5)).isEqualTo(AllowState.ALLOWED)
        assertThat(first.stateOf(RadioGeneration.G4)).isEqualTo(AllowState.ALLOWED)
        assertThat(first.stateOf(RadioGeneration.G3)).isEqualTo(AllowState.ALLOWED)
        assertThat(first.stateOf(RadioGeneration.G2)).isEqualTo(AllowState.BLOCKED)
        assertThat(first.requireEncryption).isTrue()
        assertThat(first.wifiCalling).isEqualTo(WifiCallingMode.OFF)
        assertThat(RadioGeneration.entries.map { allowed.rows[1].stateOf(it) }.toSet()).containsExactly(AllowState.UNKNOWN)
        assertThat(allowed.rows[1].requireEncryption).isNull()
        // SIM 1 has an avoidance that failed: only the applied one on SIM 0 counts.
        assertThat(allowed.avoidedCells).isEqualTo(1)
        assertThat(allowed.checkedMs).isEqualTo(50_000L)
    }

    @Test
    fun `a generation whose state could not be read shows unknown, the others keep their state`() = runTest {
        readback.sims = listOf(SimSlot(0))
        readback.reads = mapOf(
            SimSlot(0) to {
                SimReadback(
                    SimSlot(0),
                    generations = RadioGenerations.allowedBy(NetworkTypeBits.ALL_KNOWN),
                    unknownGenerations = setOf(RadioGeneration.G2),
                )
            },
        )

        val row = model().allowedNow().first().rows.single()

        assertThat(row.stateOf(RadioGeneration.G2)).isEqualTo(AllowState.UNKNOWN)
        assertThat(row.stateOf(RadioGeneration.G4)).isEqualTo(AllowState.ALLOWED)
    }

    @Test
    fun `a SIM that cannot be read shows unknown and the others still show`() = runTest {
        readback.sims = listOf(SimSlot(0), SimSlot(1))
        readback.reads = mapOf(
            SimSlot(0) to { error("binder died") },
            SimSlot(1) to { SimReadback(SimSlot(1), generations = setOf(RadioGeneration.G4)) },
        )

        val allowed = model().allowedNow().first()

        assertThat(allowed.rows[0].stateOf(RadioGeneration.G4)).isEqualTo(AllowState.UNKNOWN)
        assertThat(allowed.rows[1].stateOf(RadioGeneration.G4)).isEqualTo(AllowState.ALLOWED)
        assertThat(allowed.rows[1].stateOf(RadioGeneration.G5)).isEqualTo(AllowState.BLOCKED)
    }

    @Test
    fun `a phone with no readable SIM list gives an empty matrix, not a failure`() = runTest {
        readback.simsFail = true

        val allowed = model().allowedNow().first()

        assertThat(allowed.rows).isEmpty()
        assertThat(allowed.avoidedCells).isEqualTo(0)
    }

    @Test
    fun `the matrix is read again after a journal change and after a radio event`() = runTest {
        val model = model()

        model.allowedNow().test {
            awaitItem()
            val afterFirst = readback.readCount.get()
            // A record that only began gives one journal change, so one more read.
            store.add(journalRecord(1, state = JournalState.BEGUN))
            awaitItem()
            assertThat(readback.readCount.get()).isGreaterThan(afterFirst)
            val afterJournal = readback.readCount.get()
            readback.changeEvents.emit(Unit)
            awaitItem()
            assertThat(readback.readCount.get()).isGreaterThan(afterJournal)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `generations come from the mask groups`() {
        assertThat(RadioGenerations.allowedBy(0L)).isEmpty()
        assertThat(RadioGenerations.allowedBy(NetworkTypeBits.GSM)).containsExactly(RadioGeneration.G2)
        assertThat(RadioGenerations.allowedBy(NetworkTypeBits.LTE_CA)).containsExactly(RadioGeneration.G4)
        assertThat(RadioGenerations.allowedBy(NetworkTypeBits.HSPAP or NetworkTypeBits.EDGE))
            .containsExactly(RadioGeneration.G3, RadioGeneration.G2)
        assertThat(RadioGenerations.allowedBy(NetworkTypeBits.REFERENCE_BASELINE))
            .containsExactly(RadioGeneration.G5, RadioGeneration.G4, RadioGeneration.G3, RadioGeneration.G2)
        assertThat(RadioGenerations.allowedBy(NetworkTypeBits.REFERENCE_BASELINE and NetworkTypeBits.TWO_G.inv()))
            .containsExactly(RadioGeneration.G5, RadioGeneration.G4, RadioGeneration.G3)
    }
}
