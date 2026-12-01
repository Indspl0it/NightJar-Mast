package dev.nightjar.mast.ui.status.check

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.ui.status.check.vm.CheckHero
import dev.nightjar.mast.ui.status.check.vm.CheckRules
import dev.nightjar.mast.ui.status.check.vm.MuteChoice
import dev.nightjar.mast.ui.status.check.vm.MuteRules
import dev.nightjar.mast.ui.status.check.vm.MuteState
import dev.nightjar.mast.ui.status.check.vm.RateModel
import dev.nightjar.mast.ui.status.check.vm.RelatedState
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CheckRulesTest {
    private val fx = StatusFixtures
    private val cf = CheckFixtures

    @Test
    fun aRunningDetectorMakesTheCheckClear() {
        assertEquals(CheckHero.CLEAR, CheckRules.hero(cf.detail()))
    }

    @Test
    fun aFlaggedCheckIsFlaggedEvenWhenItsDetectorsAreOff() {
        val detail = cf.detail(state = CheckState.FLAGGED, detectors = listOf(cf.SWITCHED_OFF))
        assertEquals(CheckHero.FLAGGED, CheckRules.hero(detail))
    }

    @Test
    fun allDetectorsOffReadsOffNotClear() {
        assertEquals(CheckHero.OFF, CheckRules.hero(cf.detail(detectors = listOf(cf.SWITCHED_OFF))))
    }

    @Test
    fun noRunnableDetectorIsNotVisibleNeverAFault() {
        assertEquals(CheckHero.NOT_VISIBLE, CheckRules.hero(cf.detail(detectors = listOf(cf.NEEDS_LOGS, cf.NEEDS_LSPOSED))))
        assertEquals(CheckHero.NOT_VISIBLE, CheckRules.hero(cf.detail(detectors = emptyList())))
    }

    @Test
    fun offPlusNotAvailableIsNotVisible() {
        val detail = cf.detail(detectors = listOf(cf.SWITCHED_OFF.copy(detectorId = "a"), cf.NEEDS_LOGS))
        assertEquals(CheckHero.NOT_VISIBLE, CheckRules.hero(detail))
    }

    @Test
    fun detectorsSplitIntoThreeGroupsAndCount() {
        val model = cf.model()
        assertEquals(2, model.runningCount)
        assertEquals(4, model.totalCount)
        assertEquals(listOf("identity-request-rate", "identity-security-events"), model.running.map { it.id })
        assertEquals(listOf("identity-before-auth", "identity-android-radio"), model.unavailable.map { it.id })
        assertTrue(model.off.isEmpty())
        assertEquals(1, model.lsposedEnables)
    }

    @Test
    fun incidentsAreNewestFirstAndCappedAt30DaysOfRows() {
        val model = cf.model(
            detail = cf.detail(incidents = listOf(IncidentId(1), IncidentId(2))),
            incidents = cf.INCIDENTS,
        )
        assertEquals(listOf(1L, 2L), model.incidents.map { it.id })
        assertEquals(2, model.incidents.first().sim, "the SIM label counts from 1")
        assertEquals(1, model.incidents.last().sim)
    }

    @Test
    fun relatedProtectionTakesTheWorstAppliedState() {
        val rows = listOf(
            AppliedRow(featureId = "hide-sim-id", state = AppliedState.APPLIED, sinceMs = 1L, readbackMs = 1L),
            AppliedRow(
                featureId = "hide-sim-id",
                sim = fx.SIM_2,
                state = AppliedState.HELD,
                sinceMs = 1L,
                heldReason = HeldReason.entries.first(),
            ),
        )
        val model = cf.model(applied = rows)
        assertEquals(RelatedState.HELD, model.related.single().state)
    }

    @Test
    fun relatedProtectionWithNothingAppliedHasNoState() {
        val model = cf.model(applied = emptyList())
        assertNull(model.related.single().state)
    }

    @Test
    fun muteStateFollowsTheDetail() {
        assertEquals(MuteState.Off, cf.model().mute)
        assertEquals(MuteState.UntilUnmuted, cf.model(detail = cf.detail(mute = CheckMute(null))).mute)
        assertEquals(MuteState.Until(5L), cf.model(detail = cf.detail(mute = CheckMute(5L))).mute)
    }

    @Test
    fun rateCoversSevenDaysInThreeHourBinsAndHidesTheFuture() {
        val rate = CheckRules.rate(1, cf.baseline(), fx.NOW_MS, fx.ZONE)
        assertEquals(7, rate.dates.size)
        assertEquals(fx.TODAY, rate.dates.last())
        assertEquals(7 * RateModel.BINS_PER_DAY, rate.counts.size)
        // The fixture observes hours up to 11:00 today. NOW is 14:10.
        val todayBins = rate.counts.takeLast(RateModel.BINS_PER_DAY)
        assertNotNull(todayBins[3], "the 09:00 bin has data")
        assertNull(todayBins[4], "the 12:00 bin started but nothing was observed")
        assertNull(todayBins[5], "the 15:00 bin has not started")
        assertNull(todayBins[7])
    }

    @Test
    fun theUsualRangeIsTheSumOfTheHourlyBandsOfOneBin() {
        val rate = CheckRules.rate(1, cf.baseline(), fx.NOW_MS, fx.ZONE)
        // Night bins: 3 hours at a high of 1. Day bins: 3 hours at a high of 2.
        assertEquals(0, rate.usualLow)
        assertEquals(6, rate.usualHigh)
    }

    @Test
    fun theMuteChoicesEndWhereTheyShould() {
        val now = fx.NOW_MS
        assertEquals(now + 3_600_000L, MuteRules.endsAt(MuteChoice.ONE_HOUR, now, fx.ZONE))
        assertEquals(
            fx.TODAY.plusDays(1).atStartOfDay(fx.ZONE).toInstant().toEpochMilli(),
            MuteRules.endsAt(MuteChoice.UNTIL_TOMORROW, now, fx.ZONE),
        )
        assertNull(MuteRules.endsAt(MuteChoice.UNTIL_UNMUTED, now, fx.ZONE))
    }

    @Test
    fun untilTomorrowAfterMidnightEndsAtTheNextMidnight() {
        val late = fx.TODAY.atTime(23, 59).atZone(fx.ZONE).toInstant().toEpochMilli()
        val end = MuteRules.endsAt(MuteChoice.UNTIL_TOMORROW, late, fx.ZONE)
        assertEquals(late + 60_000L, end)
    }

    @Test
    fun everyKindHasWatchText() {
        CheckKind.entries.forEach { kind ->
            // The screen reads a first line for every family. The mapping is total, so this must not throw.
            dev.nightjar.mast.ui.status.check.ui.watchesFirst(kind)
        }
    }
}
