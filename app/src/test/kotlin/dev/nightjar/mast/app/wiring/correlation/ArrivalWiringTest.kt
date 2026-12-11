package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.travel.ArrivalEntry
import dev.nightjar.mast.context.travel.ArrivalReason
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class ArrivalWiringTest {
    private class MemoryStore(var failWith: Exception? = null) : ArrivalStore {
        val rows = mutableListOf<ArrivalRecord>()

        override suspend fun add(record: ArrivalRecord) {
            failWith?.let { throw it }
            rows += record
        }

        override suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord> = rows
    }

    private val entry = ArrivalEntry(
        sim = SimSlot(1),
        atWallMs = 5_000,
        atElapsedNs = 9,
        mcc = "424",
        placeName = "United Arab Emirates",
        reason = ArrivalReason.NEW_COUNTRY,
        offMinutes = 190,
    )

    @Test
    fun anArrivalEntryBecomesOneStoredRecord() = runTest {
        val store = MemoryStore()
        StoreArrivalTimeline(store).record(entry)
        assertThat(store.rows).containsExactly(
            ArrivalRecord(5_000, SimSlot(1), "424", "United Arab Emirates", "new_country", 190),
        )
    }

    @Test
    fun aFailedWriteReachesTheCallerAndTheEntryIsParkedNotLost() = runTest {
        val store = MemoryStore(failWith = IllegalStateException("disk full"))
        val timeline = StoreArrivalTimeline(store)
        val result = runCatching { timeline.record(entry) }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(timeline.parkedCount).isEqualTo(1)
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun aParkedEntryIsWrittenOnceAtTheNextEventAndTimeAloneWritesNothing() = runTest {
        val store = MemoryStore(failWith = IllegalStateException("busy"))
        val timeline = StoreArrivalTimeline(store)
        runCatching { timeline.record(entry) }
        store.failWith = null
        // No timer: waiting does not write it.
        testScheduler.advanceTimeBy(3_600_000L)
        testScheduler.runCurrent()
        assertThat(store.rows).isEmpty()

        timeline.flushParked()
        assertThat(store.rows).hasSize(1)
        timeline.flushParked()
        assertThat(store.rows).hasSize(1)
        assertThat(timeline.parkedCount).isEqualTo(0)
    }

    @Test
    fun aParkedEntryGoesBeforeTheNextRecord() = runTest {
        val store = MemoryStore(failWith = IllegalStateException("busy"))
        val timeline = StoreArrivalTimeline(store)
        runCatching { timeline.record(entry) }
        store.failWith = null
        timeline.record(entry.copy(atWallMs = 9_000))
        assertThat(store.rows.map { it.atMs }).containsExactly(5_000L, 9_000L).inOrder()
    }

    @Test
    fun theParkHoldsAtMostTheLimitAndDropsTheOldest() = runTest {
        val store = MemoryStore(failWith = IllegalStateException("down"))
        val timeline = StoreArrivalTimeline(store)
        repeat(StoreArrivalTimeline.MAX_PARKED + 3) { runCatching { timeline.record(entry.copy(atWallMs = it.toLong())) } }
        assertThat(timeline.parkedCount).isEqualTo(StoreArrivalTimeline.MAX_PARKED)
        assertThat(timeline.droppedParked).isEqualTo(3L)
    }

    @Test
    fun aCancelledWriteIsNotParked() = runTest {
        val store = MemoryStore(failWith = kotlinx.coroutines.CancellationException("stop"))
        val timeline = StoreArrivalTimeline(store)
        val result = runCatching { timeline.record(entry) }
        assertThat(result.exceptionOrNull()).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
        assertThat(timeline.parkedCount).isEqualTo(0)
    }

    @Test
    fun theNamerGivesTheRegionCodeOfTheServingNetwork() = runTest {
        assertThat(TelephonyArrivalPlaceNamer { " ae " }.name("424", null)).isEqualTo("AE")
        assertThat(TelephonyArrivalPlaceNamer { mcc -> if (mcc == "424") "ae" else null }.name("404", null)).isNull()
    }

    @Test
    fun theNamerGivesNothingForNoReportABadCodeOrAFailure() = runTest {
        assertThat(TelephonyArrivalPlaceNamer { null }.name("424", null)).isNull()
        assertThat(TelephonyArrivalPlaceNamer { "" }.name("424", null)).isNull()
        assertThat(TelephonyArrivalPlaceNamer { "uae" }.name("424", null)).isNull()
        assertThat(TelephonyArrivalPlaceNamer { throw SecurityException("no") }.name("424", null)).isNull()
    }

    @Test
    fun aRegionCodeBecomesACountryNameInTheLanguageOfTheReader() {
        assertThat(regionDisplayName("AE", Locale.ENGLISH)).isEqualTo("United Arab Emirates")
        assertThat(regionDisplayName("AE", Locale.forLanguageTag("hi"))).isNotEqualTo("United Arab Emirates")
        assertThat(regionDisplayName("Dubai", Locale.ENGLISH)).isNull()
        assertThat(regionDisplayName("ae", Locale.ENGLISH)).isNull()
    }
}
