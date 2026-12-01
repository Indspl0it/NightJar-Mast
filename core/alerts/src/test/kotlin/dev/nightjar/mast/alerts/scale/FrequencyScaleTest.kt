package dev.nightjar.mast.alerts.scale

import dev.nightjar.mast.alerts.decide.Mute
import dev.nightjar.mast.alerts.decide.MuteSet
import dev.nightjar.mast.alerts.decide.TestIncidents
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.TimeSpan
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest

class FrequencyScaleTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val base: Long = LocalDate.of(2026, 11, 1).atStartOfDay(utc).toInstant().toEpochMilli()
    private val now: Long = base + 10 * DAY + 12 * HOUR
    private val window = TimeSpan(now - FrequencyScale.WINDOW_MS, now)
    private val settings = AlertSettings(digestMinuteOfDay = 8 * 60)

    private fun at(day: Int, hour: Int, minute: Int = 0) = base + day * DAY + hour * HOUR + minute * MINUTE

    private fun incident(
        id: Long,
        startMs: Long,
        verdict: Verdict,
        closedMs: Long? = null,
    ): Incident {
        val signals = listOf(TestIncidents.finding())
        return TestIncidents.incident(id = id, verdict = verdict, open = closedMs == null, signals = signals)
            .copy(startEpochMs = startMs, endEpochMs = closedMs ?: startMs)
    }

    /** A fixture with known counts. The comments give the result for Fewer, Balanced and More. */
    private val fixture: List<Incident> = listOf(
        // Heads-up at each setting. The close later replaces it and is not a new notification.
        incident(1, at(1, 10), Verdict.LIKELY_ATTACK, closedMs = at(1, 10, 20)),
        // 10 minutes later: inside every rate limit window, so silent.
        incident(2, at(1, 10, 10), Verdict.LIKELY_ATTACK),
        // 45 minutes after the heads-up: Fewer (60 min window) silent, Balanced and More heads-up.
        incident(3, at(1, 10, 45), Verdict.LIKELY_ATTACK),
        // Two "suspicious" before the 08:00 digest: Fewer holds both for one digest.
        incident(4, at(2, 7), Verdict.WORTH_A_LOOK),
        incident(5, at(2, 7, 30), Verdict.WORTH_A_LOOK, closedMs = at(2, 9)),
        // After the digest time: Fewer holds it for the next day.
        incident(6, at(3, 9), Verdict.WORTH_A_LOOK),
        // Info never notifies.
        incident(7, at(3, 10), Verdict.INFO),
        // Opened before the window: not replayed.
        incident(9, now - 29 * DAY, Verdict.LIKELY_ATTACK),
        // Held for a digest that comes after now: not received yet.
        incident(10, at(10, 11), Verdict.WORTH_A_LOOK),
    )

    @Test
    fun fixtureGivesTheKnownCountsForEachSetting() {
        val estimate = FrequencyScale.replay(fixture, window, settings, MuteSet.NONE, utc)
        assertEquals(ScaleCount(headsUp = 1, silent = 2, digests = 2), estimate.counts[AlertFrequency.FEWER])
        assertEquals(ScaleCount(headsUp = 2, silent = 5, digests = 0), estimate.counts[AlertFrequency.BALANCED])
        assertEquals(ScaleCount(headsUp = 2, silent = 5, digests = 0), estimate.counts[AlertFrequency.MORE])
        assertEquals(5, estimate.counts.getValue(AlertFrequency.FEWER).total)
        assertEquals(8, estimate.incidents)
        assertEquals(0, estimate.droppedIncidents)
    }

    @Test
    fun replayIsTheSameInAnyInputOrder() {
        val forward = FrequencyScale.replay(fixture, window, settings, MuteSet.NONE, utc)
        val backward = FrequencyScale.replay(fixture.reversed(), window, settings, MuteSet.NONE, utc)
        assertEquals(forward, backward)
    }

    @Test
    fun mutedSignalGivesNoNotification() {
        val mutes = MuteSet(listOf(Mute(TestIncidents.SIGNAL, null, mutedMs = base, untilMs = null)))
        val estimate = FrequencyScale.replay(fixture, window, settings, mutes, utc)
        for (frequency in AlertFrequency.entries) {
            assertEquals(ScaleCount(0, 0, 0), estimate.counts[frequency], frequency.name)
        }
    }

    @Test
    fun noIncidentGivesZeroForEverySetting() {
        val estimate = FrequencyScale.replay(emptyList(), window, settings, MuteSet.NONE, utc)
        assertEquals(AlertFrequency.entries.toSet(), estimate.counts.keys)
        assertEquals(setOf(ScaleCount(0, 0, 0)), estimate.counts.values.toSet())
    }

    @Test
    fun repeatedIncidentIsReplayedOnce() {
        val twice = listOf(fixture[0], fixture[0])
        val estimate = FrequencyScale.replay(twice, window, settings, MuteSet.NONE, utc)
        assertEquals(1, estimate.incidents)
        assertEquals(1, estimate.counts.getValue(AlertFrequency.BALANCED).headsUp)
    }

    @Test
    fun incidentsAboveTheLimitAreCounted() {
        val many = (1..FrequencyScale.MAX_INCIDENTS + 3).map { incident(it.toLong(), at(1, 0) + it, Verdict.INFO) }
        val estimate = FrequencyScale.replay(many, window, settings, MuteSet.NONE, utc)
        assertEquals(FrequencyScale.MAX_INCIDENTS, estimate.incidents)
        assertEquals(3, estimate.droppedIncidents)
    }

    @Test
    fun nextDigestIsTodayOrTomorrow() {
        assertEquals(at(2, 8), FrequencyScale.nextDigestMs(at(2, 7), 8 * 60, utc))
        assertEquals(at(2, 8), FrequencyScale.nextDigestMs(at(2, 8), 8 * 60, utc))
        assertEquals(at(3, 8), FrequencyScale.nextDigestMs(at(2, 8, 1), 8 * 60, utc))
        assertEquals(at(3, 23, 59), FrequencyScale.nextDigestMs(at(3, 0), 99_999, utc))
    }

    @Test
    fun estimateReadsTheLast28DaysFromTheReader() = runTest {
        var asked: TimeSpan? = null
        val reader = object : IncidentReader {
            override fun incident(id: IncidentId): Flow<Incident?> = flowOf(null)

            override fun incidents(span: TimeSpan): Flow<List<Incident>> {
                asked = span
                return flowOf(fixture)
            }

            override fun recent(limit: Int): Flow<List<Incident>> = flowOf(emptyList())
        }
        val estimate = FrequencyScale(reader, { now }, { utc }).estimate(settings)
        assertEquals(window, asked)
        assertEquals(FrequencyScale.replay(fixture, window, settings, MuteSet.NONE, utc), estimate)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
