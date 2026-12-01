package dev.nightjar.mast.enforcement.mechanisms.selection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec
import org.junit.Test

class BandSelectionTest {
    private fun hold(netType: String, arfcn: Int, pci: Int = 1): SelectionHold {
        val bands = ChannelBands.bandsOf(netType, arfcn).sorted()
        return SelectionHold(BandSelection.keyOf(netType, arfcn, pci), BandSelection.ranOf(netType)!!, bands)
    }

    private fun open(ran: Int) = SelectionSpec(ran)

    @Test
    fun `with no limit before, every access network is listed and the held band is left out`() {
        val result = BandSelection.apply(emptyList(), listOf(hold("lte", 1300)))!!

        assertThat(result).containsExactly(
            open(SelectionSpec.GERAN),
            open(SelectionSpec.UTRAN),
            SelectionSpec(SelectionSpec.EUTRAN, ChannelBands.LTE_BANDS - 3),
            open(SelectionSpec.NGRAN),
        ).inOrder()
    }

    @Test
    fun `with no hold the list is the base, and an empty base stays a full list`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3)))

        assertThat(BandSelection.apply(base, emptyList())).isEqualTo(base)
        assertThat(BandSelection.apply(emptyList(), emptyList())).hasSize(4)
    }

    @Test
    fun `a base with specs keeps its own access networks and only the held band leaves`() {
        val base = listOf(
            SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)),
            SelectionSpec(SelectionSpec.NGRAN, setOf(78)),
        )

        val result = BandSelection.apply(base, listOf(hold("lte", 1300)))!!

        assertThat(result).containsExactly(
            SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 40)),
            SelectionSpec(SelectionSpec.NGRAN, setOf(78)),
        ).inOrder()
    }

    @Test
    fun `an access network that the base did not allow is not added`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3)))

        val result = BandSelection.apply(base, listOf(hold("nr", 632_628)))!!

        assertThat(result).isEqualTo(base)
    }

    @Test
    fun `holds on several bands add up`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(1, 3, 40)))

        val result = BandSelection.apply(base, listOf(hold("lte", 1300), hold("lte", 39_000, pci = 2)))!!

        assertThat(result).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, setOf(1)))
    }

    @Test
    fun `an NR cell leaves every band that holds its channel`() {
        val result = BandSelection.apply(emptyList(), listOf(hold("nr", 632_628)))!!

        val nr = result.single { it.ran == SelectionSpec.NGRAN }
        assertThat(nr.bands).containsNoneOf(77, 78)
        assertThat(nr.bands).contains(79)
    }

    @Test
    fun `a hold that leaves no band gives no list`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, setOf(3)))

        assertThat(BandSelection.apply(base, listOf(hold("lte", 1300)))).isNull()
    }

    @Test
    fun `a channel list leaves the channels of the held band`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, emptySet(), listOf(1300, 100)))

        val result = BandSelection.apply(base, listOf(hold("lte", 1300)))!!

        assertThat(result).containsExactly(SelectionSpec(SelectionSpec.EUTRAN, emptySet(), listOf(100)))
    }

    @Test
    fun `a channel list with only held channels gives no list`() {
        val base = listOf(SelectionSpec(SelectionSpec.EUTRAN, emptySet(), listOf(1300, 1400)))

        assertThat(BandSelection.apply(base, listOf(hold("lte", 1300)))).isNull()
    }

    @Test
    fun `a stored spec round trips and a damaged one gives null`() {
        val spec = SelectionSpec(SelectionSpec.NGRAN, setOf(78, 41), listOf(5))

        assertThat(StoredSpec.of(spec).toSpec()).isEqualTo(spec)
        assertThat(StoredSpec(99, emptyList(), emptyList()).toSpec()).isNull()
    }

    @Test
    fun `the memory keeps one session per slot and at most four`() {
        var memory = SelectionMemory()
        for (slot in 0..5) memory = memory.with(SelectionSession(slot, emptyList(), emptyList(), emptyList()))

        assertThat(memory.sessions.map { it.slot }).containsExactly(2, 3, 4, 5).inOrder()
        assertThat(memory.of(3)).isNotNull()
        assertThat(memory.of(0)).isNull()
        assertThat(memory.without(3).of(3)).isNull()
        val again = memory.with(SelectionSession(2, emptyList(), emptyList(), emptyList()))
        assertThat(again.sessions.count { it.slot == 2 }).isEqualTo(1)
    }
}
