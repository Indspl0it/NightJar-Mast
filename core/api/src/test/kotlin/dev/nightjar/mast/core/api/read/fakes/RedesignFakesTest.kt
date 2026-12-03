package dev.nightjar.mast.core.api.read.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapPathLimits
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.SignalMetric
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

/** The in-memory fakes of the redesign read interfaces behave as their contracts say. */
class RedesignFakesTest {

    private val sim1 = DesignSeed.SIM_1
    private val sim2 = DesignSeed.SIM_2
    private val today = DesignSeed.TODAY

    // --- Journal read model ---

    @Test
    fun seededAppliedRowsShowAppliedHeldAndPausedNewestFirst() = runTest {
        val rows = FakeJournalReadModel.seeded().appliedNow().first()
        assertThat(rows.map { it.state }).containsExactly(
            AppliedState.APPLIED, AppliedState.APPLIED, AppliedState.HELD, AppliedState.PAUSED,
        ).inOrder()
        assertThat(rows.zipWithNext().all { (a, b) -> a.sinceMs >= b.sinceMs }).isTrue()
        assertThat(rows.single { it.state == AppliedState.HELD }.heldReason).isEqualTo(HeldReason.NEEDS_MODEM_RESTART)
        assertThat(rows.filter { it.state == AppliedState.APPLIED }.all { it.readbackMs != null }).isTrue()
    }

    @Test
    fun theAllowedMatrixHasTheTwoSimsAndTheAvoidedCell() = runTest {
        val allowed = FakeJournalReadModel.seeded().allowedNow().first()
        assertThat(allowed.rows.map { it.sim }).containsExactly(sim1, sim2).inOrder()
        assertThat(allowed.rows.first().stateOf(RadioGeneration.G2).name).isEqualTo("BLOCKED")
        assertThat(allowed.avoidedCells).isEqualTo(1)
        assertThat(allowed.checkedMs).isNotNull()
    }

    @Test
    fun theChangeLogIsNewestFirstLimitedAndCountsRestorableRows() = runTest {
        val model = FakeJournalReadModel.seeded()
        val log = model.changeLog(limit = 3).first()
        assertThat(log.entries).hasSize(3)
        assertThat(log.entries.zipWithNext().all { (a, b) -> a.atMs >= b.atMs }).isTrue()
        // The seeded rows: 2 applied, 1 held, 1 paused. None is failed.
        assertThat(log.revertibleCount).isEqualTo(4)
        assertThat(model.changeLog(limit = 10_000).first().entries).hasSize(4)
        assertThat(log.entries.first().source).isEqualTo(ChangeSource.ATTACK)
    }

    @Test
    fun aFailedRowIsNotRestorable() = runTest {
        val model = FakeJournalReadModel(
            applied = listOf(
                AppliedRow("a", null, AppliedState.FAILED, sinceMs = 1, failureReason = "boom"),
                AppliedRow("b", null, AppliedState.APPLIED, sinceMs = 2, readbackMs = 3),
            ),
        )
        assertThat(model.changeLog(5).first().revertibleCount).isEqualTo(1)
    }

    @Test
    fun changesInASpanComeOldestFirstAndAreHalfOpen() = runTest {
        val model = FakeJournalReadModel.seeded()
        val all = model.changeLog(10).first().entries
        val from = all.minOf { it.atMs }
        val to = all.maxOf { it.atMs }
        val inside = model.changesIn(TimeSpan(from, to)).first()
        assertThat(inside.zipWithNext().all { (a, b) -> a.atMs <= b.atMs }).isTrue()
        assertThat(inside.map { it.atMs }).doesNotContain(to)
        assertThat(model.changesIn(TimeSpan(from, to + 1)).first()).hasSize(all.size)
        assertThat(model.changesIn(TimeSpan(0, 1)).first()).isEmpty()
    }

    @Test
    fun theLastChangesOfAFeatureComeNewestFirst() = runTest {
        val model = FakeJournalReadModel.seeded()
        assertThat(model.lastChangesOf("block-2g", 5).first().map { it.featureId }).containsExactly("block-2g")
        assertThat(model.lastChangesOf("unknown", 5).first()).isEmpty()
    }

    @Test
    fun badJournalReadsFailAtTheCall() {
        val model = FakeJournalReadModel()
        assertFailsWith<IllegalArgumentException> { model.changeLog(0) }
        assertFailsWith<IllegalArgumentException> { model.lastChangesOf(" ", 1) }
        assertFailsWith<IllegalArgumentException> { model.lastChangesOf("a", 0) }
        assertFailsWith<IllegalArgumentException> {
            FakeJournalReadModel(
                applied = listOf(
                    AppliedRow("a", null, AppliedState.PAUSED, sinceMs = 1),
                    AppliedRow("a", null, AppliedState.PAUSED, sinceMs = 2),
                ),
            )
        }
    }

    @Test
    fun theJournalReadModelEmitsEachNewValue() = runTest {
        val model = FakeJournalReadModel()
        model.appliedNow().test {
            assertThat(awaitItem()).isEmpty()
            model.setApplied(listOf(AppliedRow("a", null, AppliedState.PAUSED, sinceMs = 1)))
            assertThat(awaitItem()).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
        model.allowedNow().test {
            assertThat(awaitItem()).isEqualTo(AllowedNow(emptyList()))
            model.setAllowed(AllowedNow(emptyList(), avoidedCells = 2))
            assertThat(awaitItem().avoidedCells).isEqualTo(2)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aNewChangeShowsInTheLogAtOnce() = runTest {
        val model = FakeJournalReadModel()
        model.changeLog(5).test {
            assertThat(awaitItem().entries).isEmpty()
            model.addChange(
                ChangeEntry(
                    atMs = 10, featureId = "a", toValue = "on", source = ChangeSource.YOU,
                    outcome = ChangeOutcome.READ_BACK, readbackMs = 11,
                ),
            )
            assertThat(awaitItem().entries).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // --- Range summary ---

    @Test
    fun aRangeCoversTheAskedDaysAndMarksMissingDaysAsNotMonitored() = runTest {
        val reader = FakeRangeSummaryReader.seeded()
        val summary = reader.summary(today.minusDays(29), 30).first()
        assertThat(summary.days).hasSize(30)
        assertThat(summary.days.take(2).none { it.monitored }).isTrue()
        assertThat(summary.days.drop(2).all { it.monitored }).isTrue()
        assertThat(summary.to).isEqualTo(today)
    }

    @Test
    fun theTotalsAreTheSumsOfTheDays() = runTest {
        val summary = FakeRangeSummaryReader.seeded().summary(today.minusDays(29), 30).first()
        assertThat(summary.totals.incidents).isEqualTo(summary.days.sumOf { it.incidentCount })
        assertThat(summary.totals.changes).isEqualTo(2)
        assertThat(summary.totals.newCells).isEqualTo(summary.days.sumOf { it.newCells })
        val gsm = summary.totals.timeOnNetwork.single { it.netType == NetType.NET_TYPE_GSM }
        assertThat(gsm.durationMs).isEqualTo(3 * 60_000L)
        assertThat(summary.totals.blindMs).isEqualTo(60_000L)
    }

    @Test
    fun thePreviousTotalsAreNullWhenTheFakeHoldsNoEarlierDay() = runTest {
        val reader = FakeRangeSummaryReader(listOf(RangeDay(today, monitored = true, changeCount = 1)))
        assertThat(reader.summary(today, 7).first().previous).isNull()
        val later = reader.summary(today.plusDays(7), 7).first()
        assertThat(later.previous?.changes).isEqualTo(1)
        assertThat(later.totals.changes).isEqualTo(0)
    }

    @Test
    fun aBadDayCountFailsAtTheCall() {
        val reader = FakeRangeSummaryReader()
        assertFailsWith<IllegalArgumentException> { reader.summary(today, 0) }
        assertFailsWith<IllegalArgumentException> { reader.summary(today, ReadLimits.MAX_DAYS.toInt() + 1) }
        assertFailsWith<IllegalArgumentException> { FakeRangeSummaryReader(listOf(RangeDay(today, true), RangeDay(today, true))) }
    }

    @Test
    fun aRangeUpdatesWhenADayChanges() = runTest {
        val reader = FakeRangeSummaryReader()
        reader.summary(today, 1).test {
            assertThat(awaitItem().days.single().monitored).isFalse()
            reader.setDay(RangeDay(today, monitored = true))
            assertThat(awaitItem().days.single().monitored).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // --- Map path ---

    private fun point(atMs: Long) = PathPoint(atMs, 0.001, 0.002, NetType.NET_TYPE_LTE)

    @Test
    fun aPathKeepsThePointsInsideTheSpanInTimeOrder() = runTest {
        val reader = FakeMapPathReader(points = mapOf(null to listOf(point(30), point(10), point(20), point(40))))
        val path = reader.path(TimeSpan(10, 40)).first()
        assertThat(path.points.map { it.atMs }).containsExactly(10L, 20L, 30L).inOrder()
        assertThat(path.thinned).isFalse()
        assertThat(path.locationAvailable).isTrue()
    }

    @Test
    fun aLongPathIsThinnedEvenlyToTheLimit() = runTest {
        val many = (0 until MapPathLimits.MAX_POINTS * 2 + 1).map { point(it.toLong()) }
        val reader = FakeMapPathReader(points = mapOf(null to many))
        val path = reader.path(TimeSpan(0, many.size.toLong())).first()
        assertThat(path.points).hasSize(MapPathLimits.MAX_POINTS)
        assertThat(path.thinned).isTrue()
        assertThat(path.points.first().atMs).isEqualTo(0L)
        assertThat(path.points.zipWithNext().all { (a, b) -> b.atMs > a.atMs }).isTrue()
    }

    @Test
    fun aPathForOneSimUsesThePointsOfThatSim() = runTest {
        val reader = FakeMapPathReader(points = mapOf(sim1 to listOf(point(1)), null to listOf(point(1), point(2))))
        assertThat(reader.path(TimeSpan(0, 10), sim1).first().points).hasSize(1)
        assertThat(reader.path(TimeSpan(0, 10), null).first().points).hasSize(2)
        assertThat(reader.path(TimeSpan(0, 10), sim2).first().points).isEmpty()
    }

    @Test
    fun withoutLocationAccessThePathIsEmptyAndSaysSo() = runTest {
        val reader = FakeMapPathReader.seeded()
        assertThat(reader.path(TimeSpan(0, Long.MAX_VALUE / 2)).first().points).isNotEmpty()
        reader.setLocationAvailable(false)
        val path = reader.path(TimeSpan(0, Long.MAX_VALUE / 2)).first()
        assertThat(path.points).isEmpty()
        assertThat(path.locationAvailable).isFalse()
    }

    @Test
    fun hexLayersHoldEachCellOnceAndAreCapped() = runTest {
        val seeded = FakeMapPathReader.seeded().hexes(TimeSpan(0, 1)).first()
        assertThat(seeded.cells).hasSize(3)
        assertThat(seeded.edgeMetres).isEqualTo(MapPathLimits.HEX_EDGE_METRES)
        val big = (0 until MapPathLimits.MAX_HEXES + 5).map { RedesignSeed.hexCell(it.toLong(), 0.0, 0.0, emptyList()) }
        val capped = FakeMapPathReader(hexes = mapOf(null to big)).hexes(TimeSpan(0, 1)).first()
        assertThat(capped.cells).hasSize(MapPathLimits.MAX_HEXES)
        assertThat(capped.thinned).isTrue()
    }

    @Test
    fun theDeviceIsNotAMapSim() {
        val reader = FakeMapPathReader()
        assertFailsWith<IllegalArgumentException> { reader.path(TimeSpan(0, 1), SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { reader.hexes(TimeSpan(0, 1), SimSlot.DEVICE) }
    }

    // --- Map data status ---

    @Test
    fun theMapDataStatusStartsReadyAndEmitsEachState() = runTest {
        val feed = FakeMapDataStatusFeed()
        feed.status().test {
            assertThat(awaitItem()).isEqualTo(MapDataStatus.Ready)
            listOf(
                MapDataStatus.NotDownloaded(online = true),
                MapDataStatus.Downloading("Test region", 40),
                MapDataStatus.NeedsStorage(300_000_000L),
                MapDataStatus.Unavailable,
            ).forEach {
                feed.setStatus(it)
                assertThat(awaitItem()).isEqualTo(it)
            }
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(feed.current).isEqualTo(MapDataStatus.Unavailable)
    }

    // --- Places ---

    @Test
    fun thePlaceAtAPointIsTheSmallestPlaceThatHoldsIt() = runTest {
        val big = PlaceSummary("big", "Big", 0.0, 0.0, 5_000)
        val small = PlaceSummary("small", "Small", 0.0, 0.0, 100)
        val reader = FakePlaceReader(listOf(big, small))
        assertThat(reader.placeAt(0.0, 0.0).first()).isEqualTo(small)
        // About 1.1 km north: inside the big place only.
        assertThat(reader.placeAt(0.01, 0.0).first()).isEqualTo(big)
        // About 11 km north: inside none.
        assertThat(reader.placeAt(0.1, 0.0).first()).isNull()
    }

    @Test
    fun aTieOnTheRadiusGoesToTheLowestId() = runTest {
        val reader = FakePlaceReader(listOf(PlaceSummary("b", "B", 0.0, 0.0, 50), PlaceSummary("a", "A", 0.0, 0.0, 50)))
        assertThat(reader.placeAt(0.0, 0.0).first()?.placeId).isEqualTo("a")
    }

    @Test
    fun placesComeInNameOrderAndFollowUpdates() = runTest {
        val reader = FakePlaceReader.seeded()
        reader.places().test {
            assertThat(awaitItem().map { it.name }).containsExactly("Home", "Office").inOrder()
            reader.upsert(PlaceSummary("cafe", "cafe", 1.0, 1.0, 30))
            assertThat(awaitItem().map { it.name }).containsExactly("cafe", "Home", "Office").inOrder()
            reader.remove("home")
            assertThat(awaitItem().map { it.name }).containsExactly("cafe", "Office").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aBadPointFailsAtTheCall() {
        val reader = FakePlaceReader()
        assertFailsWith<IllegalArgumentException> { reader.placeAt(91.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { reader.placeAt(0.0, Double.NaN) }
        assertFailsWith<IllegalArgumentException> {
            FakePlaceReader(listOf(PlaceSummary("a", "A", 0.0, 0.0, 1), PlaceSummary("a", "B", 0.0, 0.0, 1)))
        }
    }

    // --- Baselines ---

    @Test
    fun aSimWithNoBaselineIsStillLearning() = runTest {
        val baseline = FakeBaselineReader().identityRequests(sim2).first()
        assertThat(baseline.learning).isTrue()
        assertThat(baseline.normal).isEmpty()
        assertThat(baseline.observed).isEmpty()
        assertThat(baseline.sim).isEqualTo(sim2)
    }

    @Test
    fun theSeededIdentityBaselineHasADayOfHourlyCounts() = runTest {
        val baseline = FakeBaselineReader.seeded().identityRequests(sim1).first()
        assertThat(baseline.learning).isFalse()
        assertThat(baseline.normal).hasSize(24)
        assertThat(baseline.observed).hasSize(24)
        assertThat(baseline.learningDays).isEqualTo(9)
    }

    @Test
    fun aSignalBaselineIsFoundByCellAndSim() = runTest {
        val reader = FakeBaselineReader.seeded()
        val baseline = reader.signal(DesignSeed.HOME_CELL, sim1).first()
        assertThat(baseline?.bands?.keys).containsExactly(SignalMetric.RSRP, SignalMetric.RSRQ, SignalMetric.SINR)
        assertThat(-95.0 in baseline!!.bands.getValue(SignalMetric.RSRP)).isTrue()
        assertThat(reader.signal(DesignSeed.HOME_CELL, sim2).first()).isNull()
        assertThat(reader.signal(DesignSeed.OFFICE_CELL, sim1).first()).isNull()
    }

    @Test
    fun baselineReadsRefuseBadInput() {
        val reader = FakeBaselineReader()
        assertFailsWith<IllegalArgumentException> { reader.identityRequests(SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { reader.signal("bad", sim1) }
        assertFailsWith<IllegalArgumentException> { reader.signal(DesignSeed.HOME_CELL, SimSlot.DEVICE) }
        val dup = IdentityRateBaseline(sim1, emptyList(), emptyList(), 0, true)
        assertFailsWith<IllegalArgumentException> { FakeBaselineReader(identity = listOf(dup, dup)) }
    }

    @Test
    fun aStoredBaselineReplacesTheLearningOne() = runTest {
        val reader = FakeBaselineReader()
        reader.identityRequests(sim1).test {
            assertThat(awaitItem().learning).isTrue()
            reader.setIdentity(IdentityRateBaseline(sim1, emptyList(), emptyList(), 7, false))
            assertThat(awaitItem().learningDays).isEqualTo(7)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // --- Check detail ---

    @Test
    fun aFamilyWithNoDetailIsNotSeenWithNoDetectors() = runTest {
        val detail = FakeCheckDetailReader().check(CheckKind.LOCATION_REQUESTS).first()
        assertThat(detail.state).isEqualTo(CheckState.NOT_SEEN)
        assertThat(detail.detectors).isEmpty()
        assertThat(detail.kind).isEqualTo(CheckKind.LOCATION_REQUESTS)
    }

    @Test
    fun theSeededIdentityCheckSaysWhyTwoDetectorsDoNotRun() = runTest {
        val detail = FakeCheckDetailReader.seeded().check(CheckKind.IDENTITY_REQUESTS).first()
        assertThat(detail.runningCount).isEqualTo(4)
        assertThat(detail.detectors).hasSize(6)
        val reasons = detail.detectors.filter { it.state == DetectorState.NOT_AVAILABLE }.map { it.unavailableReason }
        assertThat(reasons).containsExactly(UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS, UnavailableReason.NEEDS_LSPOSED)
    }

    @Test
    fun aMuteChangesOnlyTheMuteAndCanBeLifted() = runTest {
        val reader = FakeCheckDetailReader.seeded()
        reader.check(CheckKind.IDENTITY_REQUESTS).test {
            val before = awaitItem()
            reader.setMute(CheckKind.IDENTITY_REQUESTS, CheckMute(untilMs = 5))
            val muted = awaitItem()
            assertThat(muted.mute).isEqualTo(CheckMute(untilMs = 5))
            assertThat(muted.copy(mute = null)).isEqualTo(before)
            reader.setMute(CheckKind.IDENTITY_REQUESTS, null)
            assertThat(awaitItem()).isEqualTo(before)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aMuteOnAFamilyWithNoDetailKeepsTheDefaultDetail() = runTest {
        val reader = FakeCheckDetailReader()
        reader.setMute(CheckKind.MODEM, CheckMute())
        val detail = reader.check(CheckKind.MODEM).first()
        assertThat(detail.mute).isEqualTo(CheckMute())
        assertThat(detail.state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun twoDetailsForOneFamilyAreRefused() {
        val detail = CheckDetail(CheckKind.SIM, CheckState.CLEAR, emptyList())
        assertFailsWith<IllegalArgumentException> { FakeCheckDetailReader(listOf(detail, detail)) }
    }

    // --- Seed sanity ---

    @Test
    fun theSeedUsesNoRealPositionOrNetwork() {
        FakeMapPathReader.seeded()
        FakePlaceReader.seeded()
        val pathPoints = RedesignSeed.pathPoints().values.flatten()
        // Open sea off the equator: all seeded points sit within one degree of 0,0.
        assertThat(pathPoints.all { it.lat in -1.0..1.0 && it.lon in -1.0..1.0 }).isTrue()
        assertThat(RedesignSeed.places().all { it.lat in -1.0..1.0 && it.lon in -1.0..1.0 }).isTrue()
        assertThat(RedesignSeed.hexCells().flatMap { it.timeByNetType }).isNotEmpty()
    }
}
