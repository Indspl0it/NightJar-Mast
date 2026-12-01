package dev.nightjar.mast.app.debugcontrol

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.quality.overload.OverloadLoad
import dev.nightjar.mast.quality.overload.OverloadSwitch
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import org.junit.Test

class DebugControlReadsTest {

    private fun row(seq: Long, type: Int) = EventRow(
        bootId = "boot",
        source = Source.SOURCE_APP.value,
        seq = seq,
        tsElapsedNs = seq,
        tsMs = seq,
        confidence = Confidence.CONFIDENCE_HIGH.value,
        backend = OverloadLoad.BACKEND,
        type = type,
        schemaVersion = 1,
        payload = Blob.EMPTY,
    )

    @Test
    fun eventCountsListTheTotalAndTheDistinctTypes() {
        val rows = listOf(row(1, 99), row(2, 99), row(3, 57), row(4, 99))

        val counts = DebugControlReads.eventCounts(rows, limitReached = false)

        assertThat(counts["total"]).isEqualTo(4)
        assertThat(counts["types"]).isEqualTo(listOf(57, 99))
        assertThat(counts["limitReached"]).isEqualTo(false)
    }

    @Test
    fun eventCountsListAtMostTheCappedNumberOfTypes() {
        val rows = (1..(DebugControlReads.MAX_LISTED_TYPES + 5)).map { row(it.toLong(), it) }

        val counts = DebugControlReads.eventCounts(rows, limitReached = true)

        assertThat(counts["total"]).isEqualTo(DebugControlReads.MAX_LISTED_TYPES + 5)
        assertThat(counts["types"]).isEqualTo((1..DebugControlReads.MAX_LISTED_TYPES).toList())
        assertThat(counts["limitReached"]).isEqualTo(true)
    }

    @Test
    fun eventCountsOfNoRowsAreEmpty() {
        val counts = DebugControlReads.eventCounts(emptyList(), limitReached = false)

        assertThat(counts["total"]).isEqualTo(0)
        assertThat(counts["types"]).isEqualTo(emptyList<Int>())
    }

    @Test
    fun aHealthNoteIsReadFromAHealthEventOnly() {
        val health = NormalizedEvent(
            seq = 1L,
            sim = 0,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            pipeline_health = PipelineHealth(
                component = PipelineHealth.Component.COMPONENT_ANALYZER,
                component_id = "quality_overload",
                state = PipelineHealth.State.STATE_DEGRADED,
                detail_code = "throttled_queue_full",
            ),
        )
        val other = NormalizedEvent(seq = 2L, sim = 0, source = Source.SOURCE_APP)

        val note = HealthNote.of(health, atWallMs = 7L)

        assertThat(note).isEqualTo(
            HealthNote("COMPONENT_ANALYZER", "quality_overload", "STATE_DEGRADED", "throttled_queue_full", 7L),
        )
        assertThat(HealthNote.of(other, atWallMs = 7L)).isNull()
    }

    @Test
    fun healthNotesKeepTheLatestOnesAndCountAll() {
        val notes = HealthNotes(capacity = 2)
        repeat(3) { notes.add(HealthNote("c", "id$it", "s", "d", it.toLong())) }

        val (kept, seen) = notes.snapshot()

        assertThat(kept.map { it.componentId }).containsExactly("id1", "id2").inOrder()
        assertThat(seen).isEqualTo(3L)

        notes.clear()
        assertThat(notes.snapshot()).isEqualTo(emptyList<HealthNote>() to 0L)
    }

    @Test
    fun commandValuesAreCheckedAgainstTheirRanges() {
        assertThat(DebugControlCommands.parseEventRange("10", "20").getOrNull())
            .isEqualTo(DebugControlCommands.EventRange(10L, 20L))
        assertThat(DebugControlCommands.parseEventRange("20", "10").isFailure).isTrue()
        assertThat(DebugControlCommands.parseEventRange(null, "10").isFailure).isTrue()
        val tooLong = (DebugControlCommands.MAX_EVENT_RANGE_MS + 1).toString()
        assertThat(DebugControlCommands.parseEventRange("0", tooLong).isFailure).isTrue()

        assertThat(DebugControlCommands.parseProbe("5", "1").getOrNull())
            .isEqualTo(DebugControlCommands.Probe(sim = 1, count = 5))
        assertThat(DebugControlCommands.parseProbe("0", "0").isFailure).isTrue()
        assertThat(DebugControlCommands.parseProbe("5", "2").isFailure).isTrue()

        assertThat(DebugControlCommands.parseBusyOn("20", "30000", "200", "0").getOrNull())
            .isEqualTo(
                DebugControlCommands.BusyOn(cpuMsPerEvent = 20, durationMs = 30_000L, ratePerSecond = 200, sim = 0),
            )
        val tooBusy = (OverloadSwitch.MAX_CPU_MS_PER_EVENT + 1).toString()
        assertThat(DebugControlCommands.parseBusyOn(tooBusy, "1", "1", "0").isFailure).isTrue()
        assertThat(DebugControlCommands.parseBusyOn("20", "x", "1", "0").isFailure).isTrue()
        assertThat(DebugControlCommands.parseBusyOn("20", "1", "1", "99999999999999999999").isFailure).isTrue()
    }
}
