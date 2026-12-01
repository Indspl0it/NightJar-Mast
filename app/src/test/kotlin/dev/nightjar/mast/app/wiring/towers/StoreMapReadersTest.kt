package dev.nightjar.mast.app.wiring.towers

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeStore
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.store.read.map.MapPathQuery
import dev.nightjar.mast.store.read.range.RangeSummaryQuery
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Assert.assertThrows
import org.junit.Test

class StoreMapReadersTest {

    private val store = FakeStore()
    private val tableVersion = MutableStateFlow(0)
    private val changes = TableChanges { tableVersion.map { } }
    private val permission = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val slotIds = HashMap<Int, Long>()
    private val lookup = object : SimIdLookup {
        override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? = slotIds[slot.index]
    }
    private var now = 10 * HOUR

    private val sims = StoreMapSimDirectory(store.eventDao, lookup, { 0 }, { now })
    private val pathQuery = MapPathQuery(store.locationDao, store.sampleDao, sims, { now })
    private val pathReader = StoreMapPathReader(pathQuery, changes, permission, { now }, EmptyCoroutineContext)

    private suspend fun sim(slot: Int): Long {
        val id = store.eventDao.upsertSim(SimRow(iccidHash = "hash-$slot", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0, slot = slot))
        slotIds[slot] = id
        return id
    }

    private suspend fun lteSpan(simId: Long) {
        store.sampleDao.insertSpan(NetTypeSpanRow(simId = simId, startMs = 0, endMs = null, netType = "lte"))
    }

    private suspend fun fix(tsMs: Long) {
        store.locationDao.insertFixes(listOf(LocationFixRow(tsMs = tsMs, lat = 52.5, lon = 13.4, accM = 5.0, provider = "gps", moving = true)))
    }

    @Test
    fun `the device is refused when the call is made`() {
        assertThrows(IllegalArgumentException::class.java) { pathReader.path(TimeSpan(0, HOUR), SimSlot.DEVICE) }
        assertThrows(IllegalArgumentException::class.java) { pathReader.hexes(TimeSpan(0, HOUR), SimSlot.DEVICE) }
    }

    @Test
    fun `a span that reaches into the future reads again after a table change`() = runTest {
        val id = sim(0)
        lteSpan(id)
        val span = TimeSpan(0, 24 * HOUR)

        pathReader.path(span).test {
            assertThat(awaitItem().points).isEmpty()
            fix(2 * HOUR)
            tableVersion.value += 1
            assertThat(awaitItem().points).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a span in the past reads once and again only when the location permission changes`() = runTest {
        val id = sim(0)
        lteSpan(id)
        val span = TimeSpan(0, 5 * HOUR)

        pathReader.path(span).test {
            assertThat(awaitItem().points).isEmpty()
            fix(2 * HOUR)
            tableVersion.value += 1
            expectNoEvents()
            permission.tryEmit(Unit)
            assertThat(awaitItem().points).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the hex layer reads like the path`() = runTest {
        val id = sim(0)
        lteSpan(id)
        fix(2 * HOUR)

        pathReader.hexes(TimeSpan(0, 5 * HOUR)).test {
            val cell = awaitItem().cells.single()
            assertThat(cell.timeByNetType.single().netType).isEqualTo(NetType.NET_TYPE_LTE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a range summary of a wrong number of days is refused when the call is made`() {
        val reader = StoreRangeSummaryReader(
            query = RangeSummaryQuery(store.timelineDao, store.cellDao, store.journalDao, { now }, { ZoneOffset.UTC }),
            changes = changes,
            context = EmptyCoroutineContext,
        )

        assertThrows(IllegalArgumentException::class.java) { reader.summary(LocalDate.of(2026, 1, 1), 0) }
        assertThrows(IllegalArgumentException::class.java) { reader.summary(LocalDate.of(2026, 1, 1), 367) }
    }

    @Test
    fun `a range summary reads again after a table change`() = runTest {
        val reader = StoreRangeSummaryReader(
            query = RangeSummaryQuery(store.timelineDao, store.cellDao, store.journalDao, { 40 * DAY }, { ZoneOffset.UTC }),
            changes = changes,
            context = EmptyCoroutineContext,
        )
        val from = LocalDate.ofEpochDay(10)

        reader.summary(from, 2).test {
            assertThat(awaitItem().days.map { it.monitored }).containsExactly(false, false)
            val id = sim(0)
            store.sampleDao.insertSpan(NetTypeSpanRow(simId = id, startMs = 10 * DAY, endMs = 11 * DAY, netType = "gsm"))
            tableVersion.value += 1
            assertThat(awaitItem().days.map { it.monitored }).containsExactly(true, false).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the data SIM comes first and the other SIMs follow by id`() = runTest {
        val a = sim(0)
        val b = sim(1)
        val c = sim(2)

        val dataIsSecond = StoreMapSimDirectory(store.eventDao, lookup, { 1 }, { now })
        assertThat(dataIsSecond.simIds()).containsExactly(b, a, c).inOrder()

        val noData = StoreMapSimDirectory(store.eventDao, lookup, { null }, { now })
        assertThat(noData.simIds()).containsExactly(a, b, c).inOrder()

        val unknownSlot = StoreMapSimDirectory(store.eventDao, lookup, { 7 }, { now })
        assertThat(unknownSlot.simIds()).containsExactly(a, b, c).inOrder()
        assertThat(dataIsSecond.simId(SimSlot(2), 0)).isEqualTo(c)
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
