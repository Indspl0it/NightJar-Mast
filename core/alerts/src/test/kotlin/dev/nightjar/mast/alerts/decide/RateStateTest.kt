package dev.nightjar.mast.alerts.decide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.decide.TestIncidents.MINUTE
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Assert.assertThrows
import org.junit.Test

class RateStateTest {

    private fun record(id: Long, touchedMs: Long = T0, delivery: Delivery = Delivery.POSTED) = IncidentRecord(
        id = IncidentId(id),
        highestVerdict = Verdict.LIKELY_ATTACK,
        delivery = delivery,
        channel = if (delivery == Delivery.POSTED) AlertChannelId.LIKELY else null,
        foldCount = 2,
        touchedMs = touchedMs,
    )

    private fun lines(vararg body: String): String = (listOf("v1") + body).joinToString(separator = "\n")

    @Test
    fun encodeThenDecodeGivesTheSameState() {
        val state = RateState(
            lastHeadsUpMs = mapOf(SIM_1 to T0, SimSlot.DEVICE to T0 + MINUTE),
            incidents = listOf(
                record(1),
                record(2, delivery = Delivery.HELD_DIGEST),
                record(4, delivery = Delivery.NONE),
            ).associateBy { it.id },
            droppedRecords = 7,
        )
        val decoded = RateStateCodec.decode(RateStateCodec.encode(state))
        assertThat(decoded.state).isEqualTo(state)
        assertThat(decoded.badLines).isEqualTo(0)
        assertThat(decoded.unreadable).isFalse()
    }

    @Test
    fun emptyStateRoundTrips() {
        val decoded = RateStateCodec.decode(RateStateCodec.encode(RateState.EMPTY))
        assertThat(decoded.state).isEqualTo(RateState.EMPTY)
        assertThat(decoded.unreadable).isFalse()
    }

    @Test
    fun missingEmptyOrUnknownVersionGivesAnEmptyUnreadableState() {
        listOf(null, "", "v9\ns|0|1", "garbage").forEach { text ->
            val decoded = RateStateCodec.decode(text)
            assertThat(decoded.state).isEqualTo(RateState.EMPTY)
            assertThat(decoded.unreadable).isTrue()
        }
    }

    @Test
    fun badLinesAreSkippedAndCounted() {
        val text = lines(
            "s|0|$T0",
            "s|x|1",
            "s|-2|1",
            "s|1|-5",
            "s|1",
            "i|1|2|posted|2|$T0|nj_likely",
            "i|2|9|posted|2|$T0|nj_likely",
            "i|3|2|lost|2|$T0|",
            "i|4|2|posted|2|$T0|",
            "i|5|2|none|2|$T0|nj_worth",
            "i|6|2|posted|0|$T0|nj_likely",
            "i|7|2|posted|2|$T0|nj likely",
            "i|8|2|posted|2|$T0|nj_likely|extra",
            "d|x",
            "z|1",
        )
        val decoded = RateStateCodec.decode(text)
        assertThat(decoded.badLines).isEqualTo(13)
        assertThat(decoded.state.lastHeadsUpMs).containsExactly(SIM_1, T0)
        assertThat(decoded.state.incidents.keys).containsExactly(IncidentId(1))
        assertThat(decoded.unreadable).isFalse()
    }

    @Test
    fun anAlertHeldByAnOlderVersionReadsAsNoAlert() {
        val state = RateStateCodec.decode(lines("i|1|2|held_emergency|2|$T0|")).state

        assertThat(state.incidents[IncidentId(1)]?.delivery).isEqualTo(Delivery.NONE)
    }

    @Test
    fun repeatedEntriesKeepTheNewestTime() {
        val text = lines(
            "s|0|$T0",
            "s|0|${T0 + MINUTE}",
            "i|1|2|posted|2|$T0|nj_likely",
            "i|1|1|held_digest|3|${T0 + MINUTE}|",
        )
        val state = RateStateCodec.decode(text).state
        assertThat(state.lastHeadsUpMs[SIM_1]).isEqualTo(T0 + MINUTE)
        assertThat(state.incidents[IncidentId(1)]?.delivery).isEqualTo(Delivery.HELD_DIGEST)
    }

    @Test
    fun decodeKeepsTheCapsAndCountsWhatItDrops() {
        val body = (1..(RateState.MAX_INCIDENTS + 10)).map { "i|$it|2|posted|2|${T0 + it}|nj_likely" } +
            (0 until RateState.MAX_SIM_WINDOWS + 3).map { "s|$it|${T0 + it}" }
        val decoded = RateStateCodec.decode(lines(*body.toTypedArray()))
        assertThat(decoded.state.incidents).hasSize(RateState.MAX_INCIDENTS)
        // The records touched last stay.
        assertThat(decoded.state.incidents.keys).doesNotContain(IncidentId(1))
        assertThat(decoded.state.incidents.keys).contains(IncidentId(RateState.MAX_INCIDENTS + 10L))
        assertThat(decoded.state.droppedRecords).isEqualTo(10)
        assertThat(decoded.state.lastHeadsUpMs).hasSize(RateState.MAX_SIM_WINDOWS)
    }

    @Test
    fun tooManyLinesAreCountedAsBad() {
        val body = (1..1100).map { "d|$it" }
        val decoded = RateStateCodec.decode(lines(*body.toTypedArray()))
        assertThat(decoded.badLines).isEqualTo(1100 - 1024)
        assertThat(decoded.state.droppedRecords).isEqualTo(1024)
    }

    @Test
    fun withRecordDropsTheOldestRecordWhenFull() {
        var state = RateState.EMPTY
        (1..RateState.MAX_INCIDENTS).forEach { state = state.withRecord(record(it.toLong(), touchedMs = T0 + it)) }
        state = state.withRecord(record(1000, touchedMs = T0 + 5000))
        assertThat(state.incidents).hasSize(RateState.MAX_INCIDENTS)
        assertThat(state.incidents.keys).doesNotContain(IncidentId(1))
        assertThat(state.incidents.keys).contains(IncidentId(1000))
        assertThat(state.droppedRecords).isEqualTo(1)
    }

    @Test
    fun withRecordReplacesAnExistingRecordWithoutDropping() {
        var state = RateState.EMPTY
        (1..RateState.MAX_INCIDENTS).forEach { state = state.withRecord(record(it.toLong())) }
        state = state.withRecord(record(5, delivery = Delivery.HELD_DIGEST))
        assertThat(state.droppedRecords).isEqualTo(0)
        assertThat(state.incidents[IncidentId(5)]?.delivery).isEqualTo(Delivery.HELD_DIGEST)
    }

    @Test
    fun withHeadsUpKeepsTheNewestWindowsWithinTheCap() {
        val many = (0 until RateState.MAX_SIM_WINDOWS + 4).map { SimSlot(it) }.toSet()
        val state = RateState.EMPTY.withHeadsUp(setOf(SIM_2), T0 - MINUTE).withHeadsUp(many, T0)
        assertThat(state.lastHeadsUpMs).hasSize(RateState.MAX_SIM_WINDOWS)
        assertThat(state.lastHeadsUpMs.values.toSet()).containsExactly(T0)
    }

    @Test
    fun prunedDropsOnlyWindowsThatNoFrequencyUses() {
        val state = RateState(lastHeadsUpMs = mapOf(SIM_1 to T0, SIM_2 to T0 + 30 * MINUTE))
        val pruned = state.pruned(T0 + 60 * MINUTE)
        assertThat(pruned.lastHeadsUpMs).containsExactly(SIM_2, T0 + 30 * MINUTE)
    }

    @Test
    fun recordRejectsBadValues() {
        assertThrows(IllegalArgumentException::class.java) { record(1).copy(foldCount = 0) }
        assertThrows(IllegalArgumentException::class.java) { record(1).copy(channel = null) }
        assertThrows(IllegalArgumentException::class.java) { record(1).copy(channel = "a|b") }
        assertThrows(IllegalArgumentException::class.java) { record(1, delivery = Delivery.NONE).copy(channel = "x") }
    }
}
