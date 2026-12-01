package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarResult
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellBarPort
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec
import dev.nightjar.mast.enforcement.mechanisms.selection.CellHistory
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionCellBarPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionChannelsPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionMemory
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionReading
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionWriting
import kotlinx.coroutines.test.runTest
import org.junit.Test

class FallbackCellBarPortTest {
    private class FakeOem(var answer: BarResult) : CellBarPort {
        val bars = mutableListOf<BarCell>()
        val unbars = mutableListOf<BarCell>()

        override suspend fun locate(cellKey: String): BarCell? = BarCell("lte", 1300, 7)

        override suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
            bars += cell
            return answer
        }

        override suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
            unbars += cell
            return BarResult.Done
        }
    }

    private class FakeChannels : SelectionChannelsPort {
        var list: List<SelectionSpec> = emptyList()

        override suspend fun read(slot: Int): SelectionReading = SelectionReading.Specs(list)

        override suspend fun write(slot: Int, specs: List<SelectionSpec>): SelectionWriting {
            list = specs
            return SelectionWriting.Done
        }
    }

    private val cell = BarCell("lte", 1300, 7)
    private val slot = SimSlot(0)
    private val txn = TxnId(1)
    private val channels = FakeChannels()

    private fun kotlinx.coroutines.test.TestScope.selection() = SelectionCellBarPort(
        port = channels,
        memory = InMemoryActionMemoryStore(SelectionMemory()),
        history = CellHistory { _, _ -> listOf(100, 1300) },
        locator = { null },
        wallMs = { 1_000L },
    )

    @Test
    fun `a bar that the OEM port takes does not touch the band selection`() = runTest {
        val oem = FakeOem(BarResult.Done)
        val port = FallbackCellBarPort(oem, selection())

        assertThat(port.bar(slot, cell, txn)).isEqualTo(BarResult.Done)

        assertThat(channels.list).isEmpty()
    }

    @Test
    fun `a bar that the OEM port refuses for its capability goes to the band selection`() = runTest {
        val oem = FakeOem(BarResult.Refused(FallbackCellBarPort.OEM_UNAVAILABLE))
        val port = FallbackCellBarPort(oem, selection())

        assertThat(port.bar(slot, cell, txn)).isEqualTo(BarResult.Done)

        assertThat(channels.list).isNotEmpty()
    }

    @Test
    fun `any other answer of the OEM port is final`() = runTest {
        for (answer in listOf(BarResult.Failed("x"), BarResult.Uncertain("y"), BarResult.Refused("emergency"))) {
            val port = FallbackCellBarPort(FakeOem(answer), selection())

            assertThat(port.bar(slot, cell, txn)).isEqualTo(answer)
        }
        assertThat(channels.list).isEmpty()
    }

    @Test
    fun `an unbar goes to the band selection while it holds the cell, else to the OEM port`() = runTest {
        val oem = FakeOem(BarResult.Refused(FallbackCellBarPort.OEM_UNAVAILABLE))
        val port = FallbackCellBarPort(oem, selection())

        port.bar(slot, cell, txn)
        assertThat(port.unbar(slot, cell, txn)).isEqualTo(BarResult.Done)
        assertThat(channels.list).isEmpty()
        assertThat(oem.unbars).isEmpty()

        port.unbar(slot, cell, txn)
        assertThat(oem.unbars).containsExactly(cell)
    }

    @Test
    fun `locate comes from the OEM port`() = runTest {
        val port = FallbackCellBarPort(FakeOem(BarResult.Done), selection())

        assertThat(port.locate("lte:x")).isEqualTo(cell)
    }
}
