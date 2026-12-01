package dev.nightjar.mast.research.livelog.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import org.junit.Test

class LiveLogRowsTest {
    private fun line(id: Long, text: String, source: ConsoleSource = ConsoleSource.F3, sim: Int = 0, at: Long = id * 100) =
        ConsoleLine(id = id, atMs = at, sim = sim, source = source, text = text)

    @Test
    fun identicalLinesInARowShowOnceWithACount() {
        val rows = buildLogRows(listOf(line(0, "rrc idle"), line(1, "rrc idle"), line(2, "rrc idle"), line(3, "rrc connected")))
        assertThat(rows.map { it.message to it.count }).containsExactly("rrc idle" to 3, "rrc connected" to 1).inOrder()
        assertThat(rows[0].key).isEqualTo(0)
        assertThat(rows[0].atMs).isEqualTo(200)
    }

    @Test
    fun linesThatAreNotNextToEachOtherStaySeparate() {
        val rows = buildLogRows(listOf(line(0, "a"), line(1, "b"), line(2, "a")))
        assertThat(rows.map { it.count }).containsExactly(1, 1, 1)
    }

    @Test
    fun aDifferentSourceOrSimBreaksTheRun() {
        val rows = buildLogRows(
            listOf(
                line(0, "same"),
                line(1, "same", source = ConsoleSource.QMI),
                line(2, "same", source = ConsoleSource.QMI, sim = 1),
            ),
        )
        assertThat(rows.map { it.count }).containsExactly(1, 1, 1)
    }

    @Test
    fun anEventRowShowsTheNameAndMutedDetail() {
        val rows = buildLogRows(listOf(line(0, "network_type · qualcomm · seq 1175", ConsoleSource.EVENT)))
        assertThat(rows.single().message).isEqualTo("network_type")
        assertThat(rows.single().detail).isEqualTo("qualcomm · seq 1175")
    }

    @Test
    fun eventsWithTheSameNameAndBackendGroupAndShowTheNewestSequence() {
        val rows = buildLogRows(
            listOf(
                line(0, "cell_info · qualcomm · seq 10", ConsoleSource.EVENT),
                line(1, "cell_info · qualcomm · seq 11", ConsoleSource.EVENT),
                line(2, "cell_info · android · seq 12", ConsoleSource.EVENT),
            ),
        )
        assertThat(rows.map { it.count }).containsExactly(2, 1).inOrder()
        assertThat(rows[0].detail).isEqualTo("qualcomm · seq 11")
    }

    @Test
    fun anEventTextWithoutTheSeparatorStaysWhole() {
        val rows = buildLogRows(listOf(line(0, "event", ConsoleSource.EVENT)))
        assertThat(rows.single().message).isEqualTo("event")
        assertThat(rows.single().detail).isNull()
    }

    @Test
    fun noLinesGiveNoRows() {
        assertThat(buildLogRows(emptyList())).isEmpty()
    }
}
