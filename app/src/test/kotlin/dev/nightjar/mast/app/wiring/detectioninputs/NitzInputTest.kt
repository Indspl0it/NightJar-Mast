package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class NitzInputTest {

    /** Result OK, then a 3GPP time TLV: 2023-11-13 10:20:30 UTC, Monday, zone +22 quarter hours, no DST. */
    private fun reply(second: Int = 30, tz: Int = 22): ByteArray = byteArrayOf(
        0x02, 4, 0, 0, 0, 0, 0,
        0x11, 10, 0, 0xE7.toByte(), 0x07, 11, 13, 10, 20, second.toByte(), 0, tz.toByte(), 0, 8,
    )

    private val utc = 1_699_870_830_000L

    @Test
    fun parsesThe3gppTime() {
        val time = NitzInput.parse(reply())

        assertThat(time).isEqualTo(NitzInput.NetworkTime(utc, 22, 0))
    }

    @Test
    fun aNegativeZoneStaysNegative() {
        assertThat(NitzInput.parse(reply(tz = -20))?.tzQuarterHours).isEqualTo(-20)
    }

    @Test
    fun aFailureResultOrAShortReplyGivesNoTime() {
        val failed = reply().also { it[3] = 1 }

        assertThat(NitzInput.parse(failed)).isNull()
        assertThat(NitzInput.parse(byteArrayOf(0x11, 20, 0, 1))).isNull()
        assertThat(NitzInput.parse(byteArrayOf(0x02, 4, 0, 0, 0, 0, 0))).isNull()
    }

    @Test
    fun onlyANewTimeAfterTheFirstGivesAnEvent() = runTest {
        val replies = ArrayDeque(listOf(reply(30), reply(30), reply(45)))
        val seen = mutableListOf<NitzInput.Seen>()
        val now = utc + 10_000L

        val events = NitzInput.events(
            request = { CommandOutcome.Success(replies.removeFirstOrNull() ?: reply(45)) },
            wallMs = { now },
            elapsedNs = { 5_000_000_000L },
            seen = { seen += it },
            triggers = flowOf(Unit, Unit, Unit),
        ).take(1).toList()

        assertThat(events.single().network_time_observed?.delta_to_local_ms).isEqualTo(utc + 15_000L - now)
        assertThat(events.single().network_time_observed?.tz_offset_quarter_hours).isEqualTo(22)
        assertThat(seen).containsExactly(NitzInput.Seen.TIME, NitzInput.Seen.TIME, NitzInput.Seen.TIME)
    }

    @Test
    fun claimFollowsWhatTheBridgeShowed() {
        assertThat(NitzInput.availability(NitzInput.Seen.TIME).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(NitzInput.availability(NitzInput.Seen.REFUSED).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(NitzInput.availability(NitzInput.Seen.NO_TIME).status).isEqualTo(AvailabilityStatus.UNVERIFIED)
    }

    @Test
    fun theModemIsAskedAtEachTriggerAndNeverOnATimer() = runTest {
        val triggers = MutableSharedFlow<Unit>()
        var calls = 0
        val job = backgroundScope.launch {
            NitzInput.events(
                request = {
                    calls++
                    CommandOutcome.Timeout
                },
                wallMs = { utc },
                elapsedNs = { 1L },
                seen = {},
                triggers = triggers,
            ).collect {}
        }
        runCurrent()
        // Hours pass with no trigger: no request.
        testScheduler.advanceTimeBy(24L * 60 * 60 * 1_000)
        runCurrent()
        assertThat(calls).isEqualTo(0)

        triggers.emit(Unit)
        runCurrent()
        assertThat(calls).isEqualTo(1)
        // A reply without a time waits for the next trigger, not for a timer.
        testScheduler.advanceTimeBy(24L * 60 * 60 * 1_000)
        runCurrent()
        assertThat(calls).isEqualTo(1)
        triggers.emit(Unit)
        runCurrent()
        assertThat(calls).isEqualTo(2)
        job.cancel()
    }

    @Test
    fun aRefusalIsSeenAsRefused() = runTest {
        val seen = mutableListOf<NitzInput.Seen>()
        val flow = NitzInput.events(
            request = { CommandOutcome.Refused(RefuseReason.entries.first(), "message_not_allowed") },
            wallMs = { utc },
            elapsedNs = { 1L },
            seen = { seen += it },
            triggers = flowOf(Unit),
        )
        flow.toList()

        assertThat(seen.first()).isEqualTo(NitzInput.Seen.REFUSED)
    }
}
