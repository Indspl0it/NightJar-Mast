package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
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

    /** A reply with the network time [utcMs] (a whole second) and no daylight saving. */
    private fun replyFor(utcMs: Long, tz: Int = 22): ByteArray {
        val time = LocalDateTime.ofEpochSecond(utcMs / 1_000L, 0, ZoneOffset.UTC)
        return byteArrayOf(
            0x02, 4, 0, 0, 0, 0, 0,
            0x11, 10, 0,
            (time.year and 0xFF).toByte(), (time.year shr 8).toByte(),
            time.monthValue.toByte(), time.dayOfMonth.toByte(),
            time.hour.toByte(), time.minute.toByte(), time.second.toByte(),
            0, tz.toByte(), 0,
        )
    }

    private val second = 1_000L
    private val hour = 3_600_000L

    @Test
    fun aStoredOlderTimeAfterANetworkTypeChangeGivesNoEventAndTheNextNewTimeKeepsItsDifference() = runTest {
        // The phone wall clock is 2 s ahead of the network time all along.
        var clock = utc + 2 * second
        val replies = ArrayDeque(
            listOf(
                replyFor(utc),
                // After the change to 4G the modem gives a time that it stored 3 hours ago.
                replyFor(utc - 3 * hour),
                // 30 minutes after the start the network sends a new time. It reads 2 s behind the phone clock.
                replyFor(utc + 30 * 60 * second),
            ),
        )
        // The phone clock moves by one step before each trigger.
        val steps = listOf(0L, 10L * 60 * second, 20L * 60 * second)
        val seen = mutableListOf<NitzInput.Seen>()

        val events = NitzInput.events(
            request = { CommandOutcome.Success(replies.removeFirst()) },
            wallMs = { clock },
            elapsedNs = { clock * 1_000_000L },
            seen = { seen += it },
            triggers = flow {
                for (step in steps) {
                    clock += step
                    emit(Unit)
                }
            },
        ).toList()

        // The first call only sets the base, the stored older time is dropped, the third is new.
        assertThat(events).hasSize(1)
        val observed = events.single().network_time_observed
        assertThat(observed?.delta_to_local_ms).isEqualTo(-2 * second)
        assertThat(seen).containsExactly(NitzInput.Seen.TIME, NitzInput.Seen.TIME, NitzInput.Seen.TIME)
    }

    @Test
    fun theTimeDifferenceUsesTheClockAtTheStartOfTheRequest() = runTest {
        var clock = utc + 2 * second
        var calls = 0
        val events = NitzInput.events(
            request = {
                calls++
                // The request takes 3 s.
                clock += 3 * second
                CommandOutcome.Success(replyFor(if (calls == 1) utc else utc + 3 * second))
            },
            wallMs = { clock },
            elapsedNs = { clock * 1_000_000L },
            seen = {},
            triggers = flowOf(Unit, Unit),
        ).toList()

        val event = events.single()
        // The second request started at utc + 5 s on the phone clock. The new time is utc + 3 s.
        assertThat(event.ts_wall_ms).isEqualTo(utc + 5 * second)
        assertThat(event.network_time_observed?.delta_to_local_ms).isEqualTo(-2 * second)
    }

    @Test
    fun aNewTimeThatJumpsForwardKeepsItsFullDifference() = runTest {
        var clock = utc
        val replies = ArrayDeque(listOf(replyFor(utc), replyFor(utc + 3 * hour + 60 * second)))
        val events = NitzInput.events(
            request = {
                clock += 60 * second
                CommandOutcome.Success(replies.removeFirst())
            },
            wallMs = { clock },
            elapsedNs = { clock * 1_000_000L },
            seen = {},
            triggers = flowOf(Unit, Unit),
        ).toList()

        // The second request started at utc + 60 s. The network time is 3 hours ahead of that.
        assertThat(events.single().network_time_observed?.delta_to_local_ms).isEqualTo(3 * hour)
    }

    @Test
    fun theFirstTimeAfterAStartIsOnlyRememberedWhateverItsAge() = runTest {
        val events = NitzInput.events(
            request = { CommandOutcome.Success(replyFor(utc - 9 * hour)) },
            wallMs = { utc },
            elapsedNs = { 1L },
            seen = {},
            triggers = flowOf(Unit),
        ).toList()

        assertThat(events).isEmpty()
    }

    @Test
    fun aTrackerThatStartsAgainRemembersTheFirstStoredTimeAndGivesNoEvent() = runTest {
        // A bridge reconnect starts the flow again. The first stored value is old, so it gives no event.
        val replies = ArrayDeque(listOf(replyFor(utc), replyFor(utc - 5 * hour)))
        fun session() = NitzInput.events(
            request = { CommandOutcome.Success(replies.removeFirst()) },
            wallMs = { utc + 5 * hour },
            elapsedNs = { 5 * hour * 1_000_000L },
            seen = {},
            triggers = flowOf(Unit),
        )

        assertThat(session().toList()).isEmpty()
        assertThat(session().toList()).isEmpty()
    }

    @Test
    fun freshnessSeparatesFirstRepeatStaleAndNewValues() {
        val freshness = NitzInput.Freshness()
        val base = NitzInput.NetworkTime(utc, 22, 0)
        fun at(offsetMs: Long, tz: Int = 22) = NitzInput.NetworkTime(utc + offsetMs, tz, 0)
        val ns = 1_000_000_000L

        assertThat(freshness.judge(base, 0L)).isEqualTo(NitzInput.Freshness.Age.FIRST)
        assertThat(freshness.judge(base, 10 * ns)).isEqualTo(NitzInput.Freshness.Age.REPEAT)
        // 10 s passed since the last read. A value 3 hours old is older than the bound.
        assertThat(freshness.judge(at(-3 * hour), 100 * ns)).isEqualTo(NitzInput.Freshness.Age.STALE)
        // The same stored value again is a repeat, and the base value again is a repeat.
        assertThat(freshness.judge(at(-3 * hour), 110 * ns)).isEqualTo(NitzInput.Freshness.Age.REPEAT)
        assertThat(freshness.judge(base, 120 * ns)).isEqualTo(NitzInput.Freshness.Age.REPEAT)
        // A time that follows the phone clock since the last read is new.
        assertThat(freshness.judge(at(130 * second), 130 * ns)).isEqualTo(NitzInput.Freshness.Age.NEW)
    }

    @Test
    fun theBoundIsTheElapsedTimeSinceTheBaseMinusFiveSeconds() {
        val ns = 1_000_000_000L
        fun tracker(): NitzInput.Freshness {
            val freshness = NitzInput.Freshness()
            freshness.judge(NitzInput.NetworkTime(utc, 22, 0), 0L)
            // An unchanged read 100 s later: nothing new arrived in these 100 s.
            freshness.judge(NitzInput.NetworkTime(utc, 22, 0), 100 * ns)
            return freshness
        }

        // The bound for the read at 200 s is utc + 100 s - 5 s.
        assertThat(tracker().judge(NitzInput.NetworkTime(utc + 95_000L, 22, 0), 200 * ns))
            .isEqualTo(NitzInput.Freshness.Age.NEW)
        assertThat(tracker().judge(NitzInput.NetworkTime(utc + 94_999L, 22, 0), 200 * ns))
            .isEqualTo(NitzInput.Freshness.Age.STALE)
    }

    @Test
    fun aStaleValueNeverMovesTheBase() {
        val freshness = NitzInput.Freshness()
        val ns = 1_000_000_000L
        freshness.judge(NitzInput.NetworkTime(utc + hour, 22, 0), 0L)

        assertThat(freshness.judge(NitzInput.NetworkTime(utc, 22, 0), 10 * ns))
            .isEqualTo(NitzInput.Freshness.Age.STALE)
        // The base value again after 20 minutes: a repeat, and it shows that 20 minutes passed.
        assertThat(freshness.judge(NitzInput.NetworkTime(utc + hour, 22, 0), 20 * 60 * ns))
            .isEqualTo(NitzInput.Freshness.Age.REPEAT)
        // A value 10 minutes after the base time is older than the 20 minutes that were watched.
        assertThat(freshness.judge(NitzInput.NetworkTime(utc + hour + 10 * 60 * second, 22, 0), 21 * 60 * ns))
            .isEqualTo(NitzInput.Freshness.Age.STALE)
        assertThat(freshness.judge(NitzInput.NetworkTime(utc + hour + 22 * 60 * second, 22, 0), 22 * 60 * ns))
            .isEqualTo(NitzInput.Freshness.Age.NEW)
    }

    @Test
    fun aBackwardStepOfTheElapsedClockNeverRaisesTheBound() {
        val freshness = NitzInput.Freshness()
        val ns = 1_000_000_000L
        freshness.judge(NitzInput.NetworkTime(utc, 22, 0), 100 * ns)

        // The elapsed clock reads earlier than the base read: the bound stays at the base time.
        assertThat(freshness.judge(NitzInput.NetworkTime(utc + second, 22, 0), 50 * ns))
            .isEqualTo(NitzInput.Freshness.Age.NEW)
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
