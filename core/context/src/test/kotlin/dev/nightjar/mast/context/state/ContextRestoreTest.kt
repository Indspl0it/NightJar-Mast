package dev.nightjar.mast.context.state

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class ContextRestoreTest {
    private val reducer = ContextReducer()
    private val sim0 = SimSlot(0)

    /** Saved at elapsed 20 min of the old boot, wall time 1 000 000 ms. */
    private val savedElapsed = 20 * MINUTE_NS
    private val savedWall = 1_000_000L

    private fun liveRecord(): ContextRecord {
        var record = reducer.withHomePlmn(ContextRecord(sim0), Plmn("001", "01"))
        // Registration 15 minutes before saving: older than 10 minutes at restore.
        val home = RegistrationState.State.STATE_REGISTERED_HOME
        record = reducer.reduce(record, Ev.registration(savedElapsed - 15 * MINUTE_NS, home))
        // Cell 1 minute before saving: fresh at restore.
        record = reducer.reduce(record, Ev.cell(savedElapsed - MINUTE_NS))
        return record
    }

    @Test
    fun aSnapshotNeverHoldsTheHomeNetwork() {
        val snapshot = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)

        assertThat(snapshot.record.homePlmn).isNull()
        assertFailsWith<IllegalArgumentException> { ContextSnapshot(liveRecord(), savedWall, savedElapsed) }
    }

    @Test
    fun aRecentSnapshotIsRestoredOnTheNewClockWithStaleMarks() {
        val snapshot = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)
        // App restart after a reboot: 20 s later, the elapsed clock is at 5 s.
        val nowElapsed = 5 * SECOND_NS
        val restored = ContextRestore.restore(snapshot, savedWall + 20_000L, nowElapsed)!!

        assertThat(restored.homePlmn).isNull()
        assertThat(restored.cellKey!!.stale).isFalse()
        assertThat(restored.cellKey!!.atNs).isEqualTo(nowElapsed - 20 * SECOND_NS - MINUTE_NS)
        assertThat(restored.registrationState!!.stale).isTrue()
        assertThat(restored.netType!!.value).isEqualTo(NetType.NET_TYPE_LTE)

        val context = restored.toSimContext(nowElapsed)
        assertThat(context.cellKey).isNotNull()
        assertThat(context.registrationState).isNull()
    }

    @Test
    fun aLiveEventClearsTheStaleMark() {
        val snapshot = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)
        val nowElapsed = 5 * SECOND_NS
        val restored = ContextRestore.restore(snapshot, savedWall + 1_000L, nowElapsed)!!

        val home = RegistrationState.State.STATE_REGISTERED_HOME
        val updated = reducer.reduce(restored, Ev.registration(nowElapsed + 1, home))
        assertThat(updated.registrationState).isEqualTo(Stamped(home, nowElapsed + 1))
        assertThat(updated.toSimContext(nowElapsed + 2).registrationState).isEqualTo(home)
    }

    @Test
    fun anOldOrFutureSnapshotIsNotUsed() {
        val snapshot = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)

        assertThat(ContextRestore.restore(snapshot, savedWall + ContextTiming.SNAPSHOT_MAX_AGE_MS, 0)).isNotNull()
        assertThat(ContextRestore.restore(snapshot, savedWall + ContextTiming.SNAPSHOT_MAX_AGE_MS + 1, 0)).isNull()
        assertThat(ContextRestore.restore(snapshot, savedWall - 1, 0)).isNull()
    }

    @Test
    fun recordsRestoreFromTheStoreAndKeepLiveRecords() = runTest {
        val store = FakeSnapshotStore()
        store.saved[sim0] = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)
        store.saved[SimSlot(1)] = ContextSnapshot.of(ContextRecord(sim0), savedWall, savedElapsed)
        val records = ContextRecords(listOf(sim0, SimSlot(1)))
        records.setHomePlmn(sim0, Plmn("001", "01"))

        val restored = records.restore(store, savedWall + 1_000L, 5 * SECOND_NS)

        // The second snapshot names another slot, so it is not used.
        assertThat(restored).containsExactly(sim0)
        assertThat(records.record(sim0)!!.value.cellKey).isNotNull()
        // The home network read in this run stays; the snapshot never had it.
        assertThat(records.record(sim0)!!.value.homePlmn).isEqualTo(Plmn("001", "01"))
        assertThat(records.record(SimSlot(1))!!.value.cellKey).isNull()
    }

    @Test
    fun anUnreadableSnapshotStartsEmpty() = runTest {
        val store = object : ContextSnapshotStore {
            override suspend fun load(sim: SimSlot): ContextSnapshot? = throw IOException("bad file")
            override suspend fun save(snapshot: ContextSnapshot) = Unit
        }
        val records = ContextRecords(listOf(sim0))

        assertThat(records.restore(store, savedWall, 0)).isEmpty()
        assertThat(records.record(sim0)!!.value).isEqualTo(ContextRecord(sim0))
    }

    @Test
    fun restoreNeverReplacesARecordThatHasEvents() = runTest {
        val store = FakeSnapshotStore()
        store.saved[sim0] = ContextSnapshot.of(liveRecord(), savedWall, savedElapsed)
        val records = ContextRecords(listOf(sim0))
        records.apply(Ev.registration(SECOND_NS, RegistrationState.State.STATE_SEARCHING))

        assertThat(records.restore(store, savedWall + 1_000L, 2 * SECOND_NS)).isEmpty()
        assertThat(records.record(sim0)!!.value.registrationState?.value)
            .isEqualTo(RegistrationState.State.STATE_SEARCHING)
    }

    @Test
    fun snapshotsLeaveOutTheHomeNetwork() {
        val records = ContextRecords(listOf(sim0, SimSlot(1)))
        records.setHomePlmn(sim0, Plmn("001", "01"))

        val snapshots = records.snapshots(savedWall, savedElapsed)
        assertThat(snapshots.map { it.record.homePlmn }).containsExactly(null, null)
    }

    @Test
    fun suspectCellsReachTheSimContextAndStayOutOfSnapshots() {
        val records = ContextRecords(listOf(sim0, SimSlot(1)))
        assertThat(records.simContext(sim0, MINUTE_NS)!!.suspectCells).isNull()

        val cells = (1..40).map { CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = it.toLong()) }
        records.setSuspectCells(sim0, cells + cells.first())

        val context = records.simContext(sim0, MINUTE_NS)!!
        assertThat(context.suspectCells).containsExactlyElementsIn(cells.take(SimContext.MAX_SUSPECT_CELLS))
        assertThat(records.simContext(SimSlot(1), MINUTE_NS)!!.suspectCells).isNull()
        assertThat(records.snapshots(savedWall, savedElapsed).map { it.record.suspectCells }).containsExactly(null, null)

        records.setSuspectCells(sim0, emptyList())
        assertThat(records.simContext(sim0, MINUTE_NS)!!.suspectCells).isEmpty()
        records.setSuspectCells(sim0, null)
        assertThat(records.simContext(sim0, MINUTE_NS)!!.suspectCells).isNull()
    }

    @Test
    fun deviceEventsReachEverySimAndUnknownSlotsNone() {
        val records = ContextRecords(listOf(sim0, SimSlot(1)))

        // A modem restart is a device-wide event that changes the record of every SIM.
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED
        assertThat(records.apply(Ev.modem(MINUTE_NS * 10, crashed, running))).isEqualTo(2)
        assertThat(records.apply(Ev.cell(MINUTE_NS * 10, sim = 3))).isEqualTo(0)
        assertThat(records.apply(Ev.cell(MINUTE_NS * 10, sim = 1))).isEqualTo(1)
    }

    @Test
    fun theOtherSimIsKnownAlsoWhenItIsOutOfServiceOnceItHoldsASim() {
        val records = ContextRecords(listOf(sim0, SimSlot(1)))
        val none = RegistrationState.State.STATE_NO_SERVICE
        records.apply(Ev.registration(MINUTE_NS * 10, none, sim = 1))

        // A slot that reports no service but has no known SIM may be an empty slot: not another SIM.
        assertThat(records.simContext(sim0, MINUTE_NS * 10)!!.otherSim).isNull()

        // With a SIM in the slot (it has a home network) the state of the other SIM is out of service.
        records.setHomePlmn(SimSlot(1), Plmn("001", "01"))
        val other = records.simContext(sim0, MINUTE_NS * 10)!!.otherSim
        assertThat(other?.sim).isEqualTo(SimSlot(1))
        assertThat(other?.registrationState).isEqualTo(none)
        // The other direction: SIM 1 sees SIM 0 only when SIM 0 holds a SIM that reports.
        assertThat(records.simContext(SimSlot(1), MINUTE_NS * 10)!!.otherSim).isNull()

        // A state that is too old reads as unknown, never as out of service.
        val later = MINUTE_NS * 10 + ContextTiming.STALE_AFTER_NS + 1
        val stale = records.simContext(sim0, later)!!.otherSim
        assertThat(stale?.sim).isEqualTo(SimSlot(1))
        assertThat(stale?.registrationState).isNull()

        // A SIM that left the slot has no home network again: the slot is not another SIM.
        records.setHomePlmn(SimSlot(1), null)
        assertThat(records.simContext(sim0, MINUTE_NS * 10)!!.otherSim).isNull()
    }

    @Test
    fun aRegisteredOtherSimComesBeforeAnOutOfServiceOne() {
        val records = ContextRecords(listOf(sim0, SimSlot(1), SimSlot(2)))
        records.apply(Ev.registration(MINUTE_NS * 10, RegistrationState.State.STATE_NO_SERVICE, sim = 1))
        records.setHomePlmn(SimSlot(1), Plmn("001", "01"))
        records.apply(Ev.registration(MINUTE_NS * 10, RegistrationState.State.STATE_REGISTERED_HOME, sim = 2))

        assertThat(records.simContext(sim0, MINUTE_NS * 10)!!.otherSim?.sim).isEqualTo(SimSlot(2))
    }

    @Test
    fun theOtherSimIsTheRegisteredOne() {
        val records = ContextRecords(listOf(sim0, SimSlot(1)))
        records.apply(Ev.registration(MINUTE_NS * 10, RegistrationState.State.STATE_REGISTERED_HOME, sim = 1))

        assertThat(records.simContext(sim0, MINUTE_NS * 10)!!.otherSim?.sim).isEqualTo(SimSlot(1))
        assertThat(records.simContext(SimSlot(1), MINUTE_NS * 10)!!.otherSim).isNull()
        assertThat(records.simContext(SimSlot(2), MINUTE_NS * 10)).isNull()
    }

    @Test
    fun invalidSlotListsAreRefused() {
        assertFailsWith<IllegalArgumentException> { ContextRecords(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ContextRecords(listOf(SimSlot.DEVICE)) }
        assertFailsWith<IllegalArgumentException> { ContextRecords((0..4).map { SimSlot(it) }) }
    }

    private class FakeSnapshotStore : ContextSnapshotStore {
        val saved = mutableMapOf<SimSlot, ContextSnapshot>()
        override suspend fun load(sim: SimSlot): ContextSnapshot? = saved[sim]
        override suspend fun save(snapshot: ContextSnapshot) {
            saved[snapshot.record.sim] = snapshot
        }
    }
}
