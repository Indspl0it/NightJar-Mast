package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeEventDaosTest {
    private val store = FakeStore()
    private val events = store.eventDao

    @Test
    fun upsertSimKeepsOneRowPerIccidHash() = runTest {
        val id = events.upsertSim(sim())
        val again = events.upsertSim(sim().copy(operatorName = "Test"))
        assertThat(again).isEqualTo(id)
        assertThat(events.sim(id)?.operatorName).isEqualTo("Test")
        assertThat(events.simByIccidHash("hash-a")?.id).isEqualTo(id)
        assertThat(events.upsertSim(sim("hash-b"))).isNotEqualTo(id)
    }

    @Test
    fun simIdForSlotPicksTheSimFirstSeenLastAtOrBeforeTheTime() = runTest {
        val a = events.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 100, lastSeenMs = 100))
        val b = events.upsertSim(sim("hash-b").copy(slot = 0, firstSeenMs = 200, lastSeenMs = 200))
        val c = events.upsertSim(sim("hash-c").copy(slot = 1, firstSeenMs = 50, lastSeenMs = 50))
        events.upsertSim(sim("hash-d").copy(slot = null, firstSeenMs = 10, lastSeenMs = 10))
        assertThat(events.simIdForSlot(SimSlot(0), 99)).isNull()
        assertThat(events.simIdForSlot(SimSlot(0), 100)).isEqualTo(a)
        assertThat(events.simIdForSlot(SimSlot(0), 199)).isEqualTo(a)
        assertThat(events.simIdForSlot(SimSlot(0), 200)).isEqualTo(b)
        assertThat(events.simIdForSlot(SimSlot(0), Long.MAX_VALUE)).isEqualTo(b)
        assertThat(events.simIdForSlot(SimSlot(1), 60)).isEqualTo(c)
        assertThat(events.simIdForSlot(SimSlot(1), 49)).isNull()
        assertThat(events.simIdForSlot(SimSlot(2), 1000)).isNull()
    }

    @Test
    fun simIdForSlotBreaksATieOnFirstSeenByHigherId() = runTest {
        events.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 100))
        val b = events.upsertSim(sim("hash-b").copy(slot = 0, firstSeenMs = 100))
        assertThat(events.simIdForSlot(SimSlot(0), 100)).isEqualTo(b)
    }

    @Test
    fun simIdForSlotGivesNullForTheDeviceAndForARemovedSim() = runTest {
        events.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 1))
        assertThat(events.simIdForSlot(SimSlot.DEVICE, 1000)).isNull()
        events.upsertSim(sim("hash-a").copy(slot = null, firstSeenMs = 1))
        assertThat(events.simIdForSlot(SimSlot(0), 1000)).isNull()
    }

    @Test
    fun slotForSimIdGivesTheSlotOrNullForUnknownAndRemovedSims() = runTest {
        val a = events.upsertSim(sim("hash-a").copy(slot = 1))
        val b = events.upsertSim(sim("hash-b").copy(slot = null))
        assertThat(events.slotForSimId(a)).isEqualTo(SimSlot(1))
        assertThat(events.slotForSimId(b)).isNull()
        assertThat(events.slotForSimId(9999)).isNull()
        assertThat(events.slotForSimId(-1)).isNull()
        events.upsertSim(sim("hash-a").copy(slot = null))
        assertThat(events.slotForSimId(a)).isNull()
    }

    @Test
    fun upsertSimIgnoresACallerIdThatBelongsToAnotherSim() = runTest {
        val idA = events.upsertSim(sim("hash-a"))
        val idB = events.upsertSim(sim("hash-b").copy(id = idA))
        assertThat(idB).isNotEqualTo(idA)
        assertThat(events.sim(idA)?.iccidHash).isEqualTo("hash-a")
        assertThat(events.sim(idB)?.iccidHash).isEqualTo("hash-b")
    }

    @Test
    fun observeSimsEmitsCurrentThenEachChange() = runTest {
        events.observeSims().test {
            assertThat(awaitItem()).isEmpty()
            events.upsertSim(sim())
            assertThat(awaitItem().map { it.iccidHash }).containsExactly("hash-a")
            events.putMeta("schema_version", "1")
            expectNoEvents()
            events.upsertSim(sim("hash-b"))
            assertThat(awaitItem()).hasSize(2)
        }
    }

    @Test
    fun insertEventsIgnoresDuplicatesWithMinusOne() = runTest {
        val ids = events.insertEvents(listOf(event(1, 10), event(2, 20), event(1, 30)))
        assertThat(ids).containsExactly(1L, 2L, -1L).inOrder()
        assertThat(events.insertEvents(listOf(event(1, 10, bootId = "boot-2")))).containsExactly(3L)
        assertThat(events.lastSeq("boot-1", 1)).isEqualTo(2)
        assertThat(events.lastSeq("boot-9", 1)).isNull()
    }

    @Test
    fun eventsBetweenFiltersAndOrders() = runTest {
        val simId = events.upsertSim(sim())
        events.insertEvents(
            listOf(event(1, 30, simId, type = 2), event(2, 10, simId), event(3, 20), event(4, 40, simId)),
        )
        assertThat(events.eventsBetween(10, 40).map { it.seq }).containsExactly(2L, 3L, 1L).inOrder()
        assertThat(events.eventsBetween(0, 100, simId = simId).map { it.seq }).containsExactly(2L, 1L, 4L).inOrder()
        assertThat(events.eventsBetween(0, 100, types = setOf(2)).map { it.seq }).containsExactly(1L)
        assertThat(events.eventsBetween(0, 100, limit = 2).map { it.seq }).containsExactly(2L, 3L).inOrder()
        assertThat(events.eventsByIds(listOf(4, 1, 99)).map { it.seq }).containsExactly(1L, 4L).inOrder()
    }

    @Test
    fun foreignKeyFailureChangesNothing() = runTest {
        assertFailsWith<IllegalArgumentException> {
            events.insertEvents(listOf(event(1, 10), event(2, 20, simId = 42)))
        }
        assertThat(events.eventsBetween(0, 100)).isEmpty()
        assertThat(events.insertEvents(listOf(event(1, 10)))).containsExactly(1L)
    }

    @Test
    fun observeLatestIsNewestFirst() = runTest {
        events.insertEvents(listOf(event(1, 10), event(2, 30), event(3, 20)))
        events.observeLatest(2).test {
            assertThat(awaitItem().map { it.seq }).containsExactly(2L, 3L).inOrder()
        }
    }

    @Test
    fun rawFramesAndSlices() = runTest {
        val raw = store.rawDao
        val frame = RawFrameRow(bootId = "boot-1", rawRef = 7, tsMs = 5, codec = RawCodec.DIAG_HDLC)
        assertThat(raw.insertFrames(listOf(frame, frame))).containsExactly(1L, -1L).inOrder()
        assertThat(raw.framesByRefs("boot-1", listOf(7, 8))).hasSize(1)
        val incidentId = store.incidentDao.insertIncident(incident())
        val slice = RawSliceRow(
            kind = "qmdl", fromMs = 0, toMs = 100, fileName = "a.enc", sizeBytes = 10, sha256 = "00",
            reason = "on_demand", state = RawSliceState.COMPLETE, createdMs = 1,
        )
        raw.insertSlice(slice)
        raw.insertSlice(slice.copy(sizeBytes = 5, incidentId = incidentId, createdMs = 2))
        assertThat(raw.unpinnedSliceBytes()).isEqualTo(10)
        // The shared overlap rule: a slice that ends at `fromMs` still overlaps the range.
        assertThat(raw.slicesBetween(100, 200)).hasSize(2)
        assertThat(raw.slicesBetween(101, 200)).isEmpty()
        assertThat(raw.slicesBetween(50, 60)).hasSize(2)
        assertFailsWith<IllegalArgumentException> { raw.insertSlice(slice.copy(incidentId = 99)) }
    }

    @Test
    fun pinsAndPinnedEvents() = runTest {
        val pins = store.pinDao
        val incidentId = store.incidentDao.insertIncident(incident())
        val eventId = events.insertEvents(listOf(event(1, 10))).single()
        val pinId = pins.insertPin(PinRow(incidentId = incidentId, fromMs = 0, toMs = 50, reason = PinReason.INCIDENT_WINDOW, createdMs = 0))
        assertThat(pins.pinsOverlapping(50, 60).map { it.id }).containsExactly(pinId)
        assertThat(pins.pinsOverlapping(51, 60)).isEmpty()
        pins.insertPinnedEvents(listOf(PinnedEventRow(incidentId, eventId), PinnedEventRow(incidentId, eventId)))
        assertThat(pins.pinnedEventIds(incidentId)).containsExactly(eventId)
        assertThat(pins.isEventPinned(eventId)).isTrue()
        assertFailsWith<IllegalArgumentException> { pins.insertPinnedEvents(listOf(PinnedEventRow(incidentId, 99))) }
        assertThat(pins.deletePin(pinId)).isTrue()
        assertThat(pins.deletePin(pinId)).isFalse()
    }
}
