package dev.nightjar.mast.oem.oplus.fakebs

import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.NetType
import org.junit.Test

class FakeBsHistoryTest {

    // Synthetic test network 001-01. No real identifiers.
    private val cell =
        CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 4_097L)

    private fun event(id: Long, tsMs: Long, sim: Int? = 0, body: FakeBsBlocked = blocked()) =
        StoredFakeBsEvent(id, tsMs, sim, FakeBsBlocked.ADAPTER.encode(body))

    private fun blocked(arfcn: Int = 1_300, bsic: Int? = null, withCell: Boolean = true) =
        FakeBsBlocked(net_type = NetType.NET_TYPE_LTE, arfcn = arfcn, bsic = bsic, cell = if (withCell) cell else null)

    private fun history(events: List<StoredFakeBsEvent>, lsposed: Boolean?) =
        FakeBsHistory({ limit -> events.take(limit) }, { lsposed })

    @Test
    fun entriesShowTimeSimCellAndActionNewestFirst() = runTest {
        val events = listOf(event(1, 1_000), event(3, 3_000, sim = 1), event(2, 2_000, sim = null))
        val state = history(events, lsposed = true).list()
        assertEquals(listOf(3L, 2L, 1L), state.entries.map { it.eventId })
        val newest = state.entries.first()
        assertEquals(3_000L, newest.atMs)
        assertEquals(SimSlot(1), newest.sim)
        assertEquals("lte:001-01:1:4097", newest.cellKey)
        assertEquals(1_300, newest.arfcn)
        assertEquals(NetType.NET_TYPE_LTE, newest.netType)
        assertEquals(FakeBsAction.BLOCKED_BY_PHONE, newest.action)
        assertNull(state.entries[1].sim)
        assertFalse(state.showsLsposedNote)
        assertEquals(0, state.unreadable)
    }

    @Test
    fun withoutLsposedTheNoteShowsAndTheHistoryStays() = runTest {
        val events = listOf(event(1, 1_000))
        val absent = history(events, lsposed = false).list()
        assertEquals(LiveEntries.NEEDS_LSPOSED, absent.live)
        assertTrue(absent.showsLsposedNote)
        assertEquals(1, absent.entries.size)
        // An unknown hook state never reads as available.
        val unknown = history(events, lsposed = null).list()
        assertEquals(LiveEntries.UNKNOWN, unknown.live)
        assertTrue(unknown.showsLsposedNote)
    }

    @Test
    fun emptyStoreGivesAnEmptyList() = runTest {
        val state = history(emptyList(), lsposed = false).list()
        assertTrue(state.entries.isEmpty())
        assertFalse(state.truncated)
        assertTrue(state.showsLsposedNote)
    }

    @Test
    fun unreadableEventsAreLeftOutAndCounted() = runTest {
        val events = listOf(
            event(1, 1_000),
            // The cell field claims 5 bytes, but the body ends after 1.
            StoredFakeBsEvent(2, 2_000, 0, byteArrayOf(0x22, 0x05, 0x01)),
            StoredFakeBsEvent(3, -5, 0, FakeBsBlocked.ADAPTER.encode(blocked())),
            StoredFakeBsEvent(4, 4_000, 0, ByteArray(5_000)),
        )
        val state = history(events, lsposed = true).list()
        assertEquals(listOf(1L), state.entries.map { it.eventId })
        assertEquals(3, state.unreadable)
    }

    @Test
    fun missingOrInvalidFieldsBecomeNotKnown() = runTest {
        val body = FakeBsBlocked(net_type = NetType.NET_TYPE_UNSPECIFIED, arfcn = 0, bsic = 99, cell = null)
        val gsm = blocked(bsic = 21, withCell = false)
        val state = history(listOf(event(1, 1_000, sim = -1, body = body), event(2, 500, body = gsm)), true).list()
        val first = state.entries.first()
        assertNull(first.netType)
        assertNull(first.arfcn)
        assertNull(first.bsic)
        assertNull(first.cellKey)
        assertNull(first.sim)
        assertEquals(21, state.entries[1].bsic)
    }

    @Test
    fun invalidStoredSlotsNameNoSimAndKeepTheEntry() {
        for (slot in listOf(-1, -2, Int.MIN_VALUE)) {
            val entry = FakeBsHistory.toEntry(event(1, 1_000, sim = slot))
            assertEquals(1L, entry?.eventId)
            assertNull(entry?.sim)
        }
        assertEquals(SimSlot(Int.MAX_VALUE), FakeBsHistory.toEntry(event(1, 1_000, sim = Int.MAX_VALUE))?.sim)
    }

    @Test
    fun listIsBoundedAndTellsWhenMoreExist() = runTest {
        val events = (1L..30L).map { event(it, it * 1_000) }.reversed()
        val state = history(events, lsposed = true).list(limit = 10)
        assertEquals(10, state.entries.size)
        assertTrue(state.truncated)
        assertEquals(30L, state.entries.first().eventId)
        assertEquals(1, history(events, true).list(limit = 0).entries.size)
    }

    @Test
    fun repeatedEventIsListedOnce() = runTest {
        val state = history(listOf(event(1, 1_000), event(1, 1_000)), lsposed = true).list()
        assertEquals(1, state.entries.size)
    }

    @Test
    fun theEntryKeepsThePhysicalCellIdentityOfTheCellAndDropsANegativeOne() {
        val withPci = blocked(withCell = false).copy(cell = cell.copy(pci = 312))
        val negative = blocked(withCell = false).copy(cell = cell.copy(pci = -1))

        assertEquals(312, FakeBsHistory.toEntry(StoredFakeBsEvent(1, 1_000, 0, FakeBsBlocked.ADAPTER.encode(withPci)))?.pci)
        assertNull(FakeBsHistory.toEntry(StoredFakeBsEvent(2, 1_000, 0, FakeBsBlocked.ADAPTER.encode(negative)))?.pci)
        assertNull(FakeBsHistory.toEntry(event(3, 1_000))?.pci)
    }

    @Test
    fun codeInThisFolderReferencesNoWriteApi() {
        val folder = "dev/nightjar/mast/oem/oplus/fakebs"
        val roots = listOf(File("src/main/kotlin/$folder"), File("oem/oplus/src/main/kotlin/$folder"))
        val dir = roots.first { it.isDirectory }
        val sources = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(sources.isNotEmpty())
        for (file in sources) {
            val text = file.readText()
            for (token in WRITE_APIS) {
                assertFalse(text.contains(token), "${file.name} references the write API '$token'")
            }
        }
    }

    private companion object {
        val WRITE_APIS = listOf(
            "ActionPlugin", "guardedApply", "GuardedCall", "Journal", "Settings.Global", "Settings.System",
            "Settings.Secure", "ContentResolver", "execSQL", "setPreferredNetworkType", "setAllowedNetworkTypes",
            "insert(", "update(", "delete(", "putInt", "putString", "writeBytes", "FileOutputStream",
            "apply(", "revert(", "Runtime.getRuntime", "ProcessBuilder",
        )
    }
}
