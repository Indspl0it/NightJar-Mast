package dev.nightjar.mast.enforcement.mechanisms.selection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarResult
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SelectionCellBarPortTest {
    /** The phone service in memory: one list per slot. */
    private class FakeChannels : SelectionChannelsPort {
        val lists: MutableMap<Int, List<SelectionSpec>> = mutableMapOf()
        var readFails: Boolean = false
        var writeAnswer: SelectionWriting = SelectionWriting.Done
        var dropWrites: Boolean = false
        var writes: Int = 0

        override suspend fun read(slot: Int): SelectionReading =
            if (readFails) SelectionReading.Unavailable("api_missing") else SelectionReading.Specs(lists[slot].orEmpty())

        override suspend fun write(slot: Int, specs: List<SelectionSpec>): SelectionWriting {
            writes++
            if (writeAnswer == SelectionWriting.Done && !dropWrites) lists[slot] = specs
            return writeAnswer
        }
    }

    private val channels = FakeChannels()
    private val memory = InMemoryActionMemoryStore(SelectionMemory())

    /** Channels that the phone saw: one on band 1 and one on band 3 for LTE, one on n78 for NR. */
    private var seen: Map<String, List<Int>> = mapOf("lte" to listOf(100, 1300), "nr" to listOf(632_628))

    private val band3 = BarCell("lte", 1300, 11)
    private val band40 = BarCell("lte", 39_000, 12)
    private val band1 = BarCell("lte", 100, 13)
    private val slot0 = SimSlot(0)
    private val txn = TxnId(1)

    private val hour = 60L * 60L * 1_000L
    private val start = 1_000_000_000_000L

    private fun TestScope.port(store: InMemoryActionMemoryStore<SelectionMemory> = memory): SelectionCellBarPort =
        SelectionCellBarPort(
            port = channels,
            memory = store,
            history = CellHistory { netType, _ -> seen[netType].orEmpty() },
            locator = { null },
            wallMs = { start + testScheduler.currentTime },
        )

    private val everyLteBandBut3 = SelectionSpec(SelectionSpec.EUTRAN, ChannelBands.LTE_BANDS - 3)

    @Test
    fun `a bar leaves the band of the cell out of the allowed channels and keeps every other access network`() = runTest {
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Done)
        assertThat(channels.lists[0]).containsExactly(
            SelectionSpec(SelectionSpec.GERAN),
            SelectionSpec(SelectionSpec.UTRAN),
            everyLteBandBut3,
            SelectionSpec(SelectionSpec.NGRAN),
        )
        assertThat(port.holds(slot0, band3)).isTrue()
    }

    @Test
    fun `the stock channels are in the memory file before the phone changes`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()

        port.bar(slot0, band3, txn)

        val session = memory.state!!.of(0)!!
        assertThat(session.base.mapNotNull { it.toSpec() })
            .containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        assertThat(session.applied.mapNotNull { it.toSpec() })
            .containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))
        assertThat(session.holds.single().key).isEqualTo("lte:1300:11")
    }

    @Test
    fun `a hold has no end time and lasts until the unbar`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()
        port.bar(slot0, band3, txn)

        advanceTimeBy(10 * 24 * hour)
        runCurrent()
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))
        assertThat(port.holds(slot0, band3)).isTrue()

        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Done)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `a phone with no limit goes back to no limit`() = runTest {
        val port = port()
        port.bar(slot0, band3, txn)

        port.unbar(slot0, band3, txn)

        assertThat(channels.lists[0]).isEmpty()
        assertThat(memory.state!!.sessions).isEmpty()
        assertThat(port.holds(slot0, band3)).isFalse()
    }

    @Test
    fun `an unbar of a cell that is not held changes nothing`() = runTest {
        val port = port()

        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Done)

        assertThat(channels.writes).isEqualTo(0)
    }

    @Test
    fun `two held cells share the session, and the last one to end restores the stock channels`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()
        port.bar(slot0, band3, txn)
        port.bar(slot0, band40, txn)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1)))

        port.unbar(slot0, band3, txn)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3)))

        port.unbar(slot0, band40, txn)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `the first hold ends at its unbar while the second goes on`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()
        port.bar(slot0, band3, txn)
        port.bar(slot0, band40, txn)

        advanceTimeBy(hour + 1)
        runCurrent()
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1)))

        port.unbar(slot0, band3, txn)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3)))
        assertThat(port.holds(slot0, band40)).isTrue()
    }

    @Test
    fun `a bar of the same cell again keeps one entry`() = runTest {
        val port = port()
        port.bar(slot0, band3, txn)

        port.bar(slot0, band3, txn)

        val holds = memory.state!!.of(0)!!.holds
        assertThat(holds).hasSize(1)
    }

    @Test
    fun `each SIM has its own session`() = runTest {
        val port = port()

        port.bar(SimSlot(0), band3, txn)
        port.bar(SimSlot(1), band40, txn)
        port.unbar(SimSlot(0), band3, txn)

        assertThat(channels.lists[0]).isEmpty()
        assertThat(channels.lists[1]).isNotEmpty()
        assertThat(memory.state!!.sessions.map { it.slot }).containsExactly(1)
    }

    @Test
    fun `a bar is refused when the history has no cell on another band`() = runTest {
        seen = mapOf("lte" to listOf(1300, 1400))
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Refused(SelectionCellBarPort.NO_OTHER_BAND))
        assertThat(channels.writes).isEqualTo(0)
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `the guard counts the bands that the session already holds`() = runTest {
        seen = mapOf("lte" to listOf(1300, 39_000))
        val port = port()
        assertThat(port.bar(slot0, band3, txn)).isEqualTo(BarResult.Done)

        val result = port.bar(slot0, band40, txn)

        assertThat(result).isEqualTo(BarResult.Refused(SelectionCellBarPort.NO_OTHER_BAND))
        assertThat(channels.lists[0]).contains(SelectionSpec(SelectionSpec.UTRAN))
    }

    @Test
    fun `a bar is refused when the cell history cannot be read`() = runTest {
        val broken = SelectionCellBarPort(
            port = channels,
            memory = memory,
            history = CellHistory { _, _ -> error("database closed") },
            locator = { null },
            wallMs = { start },
        )

        assertThat(broken.bar(slot0, band3, txn)).isEqualTo(BarResult.Refused(SelectionCellBarPort.NO_OTHER_BAND))
        assertThat(channels.writes).isEqualTo(0)
    }

    @Test
    fun `a bar is refused when it would leave no band`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(3)))
        seen = mapOf("lte" to listOf(100))
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Refused(SelectionCellBarPort.NO_BAND_LEFT))
        assertThat(channels.writes).isEqualTo(0)
    }

    @Test
    fun `a channel in no known band is refused`() = runTest {
        val port = port()

        val result = port.bar(slot0, BarCell("lte", 20_000, 1), txn)

        assertThat(result).isEqualTo(BarResult.Refused(SelectionCellBarPort.BAND_UNKNOWN))
    }

    @Test
    fun `the device-wide slot is refused`() = runTest {
        val port = port()

        assertThat(port.bar(SimSlot.DEVICE, band3, txn)).isEqualTo(BarResult.Refused(SelectionCellBarPort.NOT_A_SIM))
        assertThat(port.unbar(SimSlot.DEVICE, band3, txn)).isEqualTo(BarResult.Refused(SelectionCellBarPort.NOT_A_SIM))
    }

    @Test
    fun `a phone service that cannot be read refuses the bar`() = runTest {
        channels.readFails = true
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Refused("api_missing"))
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `a refused write leaves no session behind`() = runTest {
        channels.writeAnswer = SelectionWriting.NotWritten("refused_by_phone_service")
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Failed("refused_by_phone_service"))
        assertThat(memory.state!!.sessions).isEmpty()
        assertThat(port.holds(slot0, band3)).isFalse()
    }

    @Test
    fun `a write with no sure answer is uncertain, and the hold still ends and restores`() = runTest {
        channels.writeAnswer = SelectionWriting.Uncertain("helper_timeout")
        val port = port()

        val result = port.bar(slot0, band3, txn)
        assertThat(result).isEqualTo(BarResult.Uncertain("helper_timeout"))
        assertThat(port.holds(slot0, band3)).isTrue()

        channels.writeAnswer = SelectionWriting.Done
        port.unbar(slot0, band3, txn)
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `a read-back that differs is uncertain`() = runTest {
        channels.dropWrites = true
        val port = port()

        val result = port.bar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Uncertain(SelectionCellBarPort.READ_BACK_MISMATCH))
    }

    @Test
    fun `channels that someone else changed during the hold are not overwritten`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()
        port.bar(slot0, band3, txn)
        val other = listOf(SelectionSpec(SelectionSpec.NGRAN, setOf(78)))
        channels.lists[0] = other
        val writes = channels.writes

        val result = port.unbar(slot0, band3, txn)

        assertThat(result).isEqualTo(BarResult.Done)
        assertThat(channels.lists[0]).isEqualTo(other)
        assertThat(channels.writes).isEqualTo(writes)
        assertThat(memory.state!!.sessions).isEmpty()
    }

    @Test
    fun `a new hold after someone else changed the channels starts from their list`() = runTest {
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        val port = port()
        port.bar(slot0, band3, txn)
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40, 41)))

        port.bar(slot0, band40, txn)

        val session = memory.state!!.of(0)!!
        assertThat(session.base.mapNotNull { it.toSpec() })
            .containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40, 41)))
    }

    @Test
    fun `the memory file that cannot be read still lets the bar run and says the old channels are not saved`() = runTest {
        memory.state = null
        val port = port()

        assertThat(port.bar(slot0, band3, txn)).isEqualTo(BarResult.DoneOldNotSaved)
        assertThat(channels.writes).isEqualTo(1)
    }

    @Test
    fun `the memory file that cannot be written still lets the bar run and says the old channels are not saved`() = runTest {
        memory.writable = false
        val port = port()

        assertThat(port.bar(slot0, band3, txn)).isEqualTo(BarResult.DoneOldNotSaved)
        assertThat(channels.writes).isEqualTo(1)
    }

    @Test
    fun `an unbar with a memory file that cannot be read has no hold to end`() = runTest {
        memory.state = null
        val port = port()

        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Done)
        assertThat(channels.writes).isEqualTo(0)
    }

    @Test
    fun `after a restart a hold goes on and ends only at its unbar`() = runTest {
        val crashed = InMemoryActionMemoryStore(SelectionMemory())
        crashed.state = SelectionMemory(
            listOf(
                SelectionSession(
                    0,
                    listOf(StoredSpec.of(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))),
                    listOf(StoredSpec.of(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))),
                    listOf(SelectionHold("lte:1300:11", SelectionSpec.EUTRAN, listOf(3))),
                ),
            ),
        )
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))
        val port = port(crashed)

        port.restoreAll()
        advanceTimeBy(10 * 24 * hour)
        runCurrent()
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))
        assertThat(port.holds(slot0, band3)).isTrue()

        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Done)
        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))
        assertThat(crashed.state!!.sessions).isEmpty()
    }

    @Test
    fun `after a restart a hold is put in force again when the phone lost the channels`() = runTest {
        val crashed = InMemoryActionMemoryStore(SelectionMemory())
        crashed.state = SelectionMemory(
            listOf(
                SelectionSession(
                    0,
                    listOf(StoredSpec.of(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))),
                    listOf(StoredSpec.of(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))),
                    listOf(SelectionHold("lte:1300:11", SelectionSpec.EUTRAN, listOf(3))),
                ),
            ),
        )
        // The phone reset to its stock list, which differs from what the session applied.
        channels.lists[0] = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))

        port(crashed).restoreAll()

        assertThat(channels.lists[0]).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)))
    }

    @Test
    fun `a failed unbar stays in the memory and nothing tries it again`() = runTest {
        val port = port()
        port.bar(slot0, band3, txn)
        channels.readFails = true

        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Failed("api_missing"))
        assertThat(memory.state!!.sessions).hasSize(1)

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(memory.state!!.sessions).hasSize(1)
    }

    @Test
    fun `a second bar that would leave no known band is refused and the first one can still end`() = runTest {
        val port = port()
        port.bar(slot0, band3, txn)

        assertThat(port.bar(slot0, band1, txn)).isEqualTo(BarResult.Refused(SelectionCellBarPort.NO_OTHER_BAND))
        assertThat(port.unbar(slot0, band3, txn)).isEqualTo(BarResult.Done)
    }
}
