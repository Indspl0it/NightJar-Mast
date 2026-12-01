package dev.nightjar.mast.ui.incident.detail

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.HourBand
import dev.nightjar.mast.core.api.read.HourCount
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.NormalBand
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.incident.detail.vm.EventSource
import dev.nightjar.mast.ui.incident.detail.vm.MessageWay
import dev.nightjar.mast.ui.incident.detail.vm.RateHistory
import dev.nightjar.mast.ui.incident.detail.vm.SequenceMessage
import dev.nightjar.mast.ui.incident.detail.vm.capSequence
import dev.nightjar.mast.ui.incident.detail.vm.toHistory
import dev.nightjar.mast.ui.incident.detail.vm.messageWayOf
import dev.nightjar.mast.ui.incident.detail.vm.parseMessage
import dev.nightjar.mast.ui.incident.detail.vm.toEventSource
import nightjar.contract.v1.Source
import org.junit.Test
import java.time.ZoneOffset

/** The event conversion of the technical details: parsing, message direction, source words, the cap. */
class EventMappingTest {

    @Test
    fun `parses top-level fields and keeps nested text`() {
        val fields = parseMessage("NormalizedEvent{seq=7, body=SecurityModeObserved{cipher=0, extra=[a, b]}, sim=0}")
        assertThat(fields.keys).containsExactly("seq", "body", "sim").inOrder()
        assertThat(fields.getValue("body")).isEqualTo("SecurityModeObserved{cipher=0, extra=[a, b]}")
        assertThat(fields.getValue("seq")).isEqualTo("7")
    }

    @Test
    fun `bad text gives no fields and never throws`() {
        assertThat(parseMessage("")).isEmpty()
        assertThat(parseMessage("no braces")).isEmpty()
        assertThat(parseMessage("Open{a=1")).isEmpty()
        assertThat(parseMessage("Name{=1, b}")).isEmpty()
    }

    @Test
    fun `message types from the network and the phone have a way, other types have none`() {
        assertThat(messageWayOf("security_mode_observed")).isEqualTo(MessageWay.CELL_TO_PHONE)
        assertThat(messageWayOf("identity_requested")).isEqualTo(MessageWay.CELL_TO_PHONE)
        assertThat(messageWayOf("registration_state")).isEqualTo(MessageWay.PHONE_TO_CELL)
        assertThat(messageWayOf("cell_changed")).isNull()
        assertThat(messageWayOf("")).isNull()
    }

    @Test
    fun `sources map to the table words`() {
        assertThat(Source.SOURCE_F3.toEventSource()).isEqualTo(EventSource.MODEM)
        assertThat(Source.SOURCE_QMI.toEventSource()).isEqualTo(EventSource.MODEM)
        assertThat(Source.SOURCE_APP.toEventSource()).isEqualTo(EventSource.APP)
        assertThat(Source.SOURCE_BRIDGE.toEventSource()).isEqualTo(EventSource.APP)
    }

    @Test
    fun `a long sequence keeps every flagged message first, then the earliest others, in time order`() {
        val many = (1..100).map { SequenceMessage(it * 1_000L, MessageWay.CELL_TO_PHONE, "paging_observed", it == 90) }
        val capped = capSequence(many)
        assertThat(capped).hasSize(24)
        assertThat(capped.map { it.atMs }).isInOrder()
        assertThat(capped.count { it.flagged }).isEqualTo(1)
        assertThat(capped.first().atMs).isEqualTo(1_000L)
        assertThat(capSequence(many.take(3))).hasSize(3)
        assertThat(capSequence(emptyList())).isEmpty()
    }

    @Test
    fun `the identity history has 8 bins per day, sums the hours and finds the incident bin`() {
        val midnight = IncidentFixtures.START_MS - IncidentFixtures.START_MS % DAY_MS
        val first = midnight - 6 * DAY_MS
        val incidentHour = IncidentFixtures.START_MS - IncidentFixtures.START_MS % HOUR_MS
        val observed = (0 until 168).map { hour ->
            val start = first + hour * HOUR_MS
            HourCount(start, if (start == incidentHour) 5 else 1)
        }
        val normal = (0 until 24).map { HourBand(it, NormalBand(0.0, 1.0)) }
        val baseline = IdentityRateBaseline(SimSlot(0), normal, observed, learningDays = 7, learning = false)

        val history = baseline.toHistory(ZoneOffset.UTC, IncidentFixtures.START_MS)!!
        assertThat(history.dayStartsMs).hasSize(7)
        assertThat(history.counts).hasSize(7 * RateHistory.BINS_PER_DAY)
        assertThat(history.usualLow).isEqualTo(0)
        assertThat(history.usualHigh).isEqualTo(3)
        assertThat(history.incidentBin).isEqualTo(6 * RateHistory.BINS_PER_DAY + 14 / 3)
        // The incident bin holds hours 12, 13 and 14: 1 + 1 + 5.
        assertThat(history.counts[history.incidentBin]).isEqualTo(7)
        assertThat(history.counts[0]).isEqualTo(3)
    }

    @Test
    fun `no history while the baseline learns or when there is nothing to show`() {
        val band = listOf(HourBand(0, NormalBand(0.0, 1.0)))
        val hour = listOf(HourCount(IncidentFixtures.START_MS, 1))
        val learning = IdentityRateBaseline(SimSlot(0), band, hour, learningDays = 1, learning = true)
        assertThat(learning.toHistory(ZoneOffset.UTC, IncidentFixtures.START_MS)).isNull()
        val empty = IdentityRateBaseline(SimSlot(0), band, emptyList(), learningDays = 7, learning = false)
        assertThat(empty.toHistory(ZoneOffset.UTC, IncidentFixtures.START_MS)).isNull()
        val flat = IdentityRateBaseline(SimSlot(0), listOf(HourBand(0, NormalBand(0.0, 0.0))), hour, 7, false)
        assertThat(flat.toHistory(ZoneOffset.UTC, IncidentFixtures.START_MS)).isNull()
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
    }
}
