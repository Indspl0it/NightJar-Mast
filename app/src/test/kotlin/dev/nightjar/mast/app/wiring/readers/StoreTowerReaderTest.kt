package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.store.FakeCellStore
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.fakes.store.FakeSampleStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStateStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStore
import dev.nightjar.mast.app.wiring.towers.testFinding
import dev.nightjar.mast.app.wiring.towers.testIncident
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

/** The trust checks of the cell screen, read from the in-memory stores. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreTowerReaderTest {
    private val sim0 = SimSlot(0)
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2027, 1, 15)
    private val startOfToday = today.atStartOfDay(zone).toInstant().toEpochMilli()
    private val now = startOfToday + 12 * HOUR_MS

    private val lteKey = CellKeys.global("lte", "001", "01", 1234L, 5678L)
    private val nrKey = CellKeys.global("nr", "001", "01", 1234L, 9_876_543L)

    // The cell data puts the tower about 1 001 m north of the phone fix.
    private val fixLat = 18.5000
    private val fixLon = 73.8000
    private val dbLat = 18.5090
    private val dbLon = 73.8000

    private class Rig(scope: TestScope, now: Long, zone: ZoneOffset) {
        val samples = FakeSampleStore()
        val cells = FakeCellStore(zone)
        val towers = FakeTowerStore()
        val incidents = FakeIncidentStore()
        val states = FakeTowerStateStore()
        val radio = LiveRadioState(FakeEventBus(), scope.backgroundScope, { now })
    }

    private fun TestScope.rig() = Rig(this, now, zone)

    private fun Rig.reader(fixes: List<PhoneFix> = emptyList(), cellStore: CellStore = cells) = StoreTowerReader(
        samples = samples,
        cells = cellStore,
        towers = towers,
        incidents = incidents,
        towerStates = states,
        radio = radio,
        clock = { now },
        changes = TestTableChanges(),
        refreshOn = emptyFlow(),
        zone = { zone },
        context = EmptyCoroutineContext,
        fixes = { from, to -> fixes.filter { it.tsMs in from..to } },
    )

    private suspend fun Rig.detail(key: String, fixes: List<PhoneFix> = emptyList()): TowerDetail =
        checkNotNull(reader(fixes).tower(key).first()) { "no tower detail for $key" }

    /** One sample every 5 s from [fromMs] to [toMs], all of the same cell. */
    private suspend fun Rig.sampleRun(
        key: String,
        fromMs: Long,
        toMs: Long,
        netType: NetType = NetType.NET_TYPE_LTE,
        ta: Int? = null,
        arfcn: Int? = null,
        pci: Int? = null,
        band: String? = null,
    ) {
        val rows = ArrayList<CellSample>()
        var ts = fromMs
        while (ts <= toMs) {
            rows += CellSample(
                tsMs = ts,
                sim = sim0,
                netType = netType,
                band = band,
                arfcn = arfcn,
                pci = pci,
                cellKey = key,
                rsrp = -95.0,
                ta = ta,
                screenOn = true,
            )
            ts += 5_000L
        }
        samples.appendSamples(rows)
    }

    private fun Rig.addDatabaseTower(radio: NetType, cid: Long, range: Int? = 500) = towers.putDatabaseRecord(
        TowerRecord(radio = radio, mcc = 1, mnc = 1, area = 1234L, cid = cid, lat = dbLat, lon = dbLon, rangeM = range),
    )

    // The newest sample of a run that ends at now - 10 s is at now - 10 s. This fix is 2 s from it.
    private val nearFix = PhoneFix(now - 12_000L, fixLat, fixLon, 15.0, moving = false)

    private fun TowerDetail.result(kind: TrustCheckKind): CheckResult? = checks.firstOrNull { it.kind == kind }?.result

    // ----- Distance.

    @Test
    fun lteTimingThatMatchesTheCellDataPassesTheDistanceCheck() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 13)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)

        val detail = rig.detail(lteKey, listOf(nearFix))

        assertThat(detail.measuredDistanceM).isEqualTo(1016)
        assertThat(detail.claimedDistanceM).isIn(990..1010)
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun lteTimingFarFromTheCellDataFailsTheDistanceCheck() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 200)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)

        val detail = rig.detail(lteKey, listOf(nearFix))

        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.FAIL)
        assertThat(detail.failedChecks).isEqualTo(1)
    }

    @Test
    fun fiveGTimingIsReadInMicrosecondsFromTheStoredSample() = runTest {
        val rig = rig()
        rig.sampleRun(nrKey, now - 20 * 60_000L, now - 10_000L, netType = NetType.NET_TYPE_NR_SA, ta = 7)
        rig.addDatabaseTower(NetType.NET_TYPE_NR_SA, 9_876_543L)

        val detail = rig.detail(nrKey, listOf(nearFix))

        assertThat(detail.measuredDistanceM).isEqualTo(1049)
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun nonStandaloneFiveGTimingIsAlsoInMicroseconds() = runTest {
        val rig = rig()
        rig.sampleRun(nrKey, now - 20 * 60_000L, now - 10_000L, netType = NetType.NET_TYPE_NR_NSA, ta = 7)
        rig.addDatabaseTower(NetType.NET_TYPE_NR_SA, 9_876_543L)

        val detail = rig.detail(nrKey, listOf(nearFix))

        assertThat(detail.measuredDistanceM).isEqualTo(1049)
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun withoutATimingAdvanceTheDistanceCheckIsNotCheckedAndNeverFails() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = null)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)

        val detail = rig.detail(lteKey, listOf(nearFix))

        assertThat(detail.measuredDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun aNotReportedTimingAdvanceGivesNoDistance() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 1282)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)

        val detail = rig.detail(lteKey, listOf(nearFix))

        assertThat(detail.measuredDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun withoutAPhoneFixTheDistanceCheckIsNotChecked() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 13)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)

        val detail = rig.detail(lteKey, fixes = emptyList())

        assertThat(detail.measuredDistanceM).isEqualTo(1016)
        assertThat(detail.claimedDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun aFixThatIsTooOldOrTooInaccurateOrMovingFarFromTheSampleIsNotUsed() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 13)
        rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5678L)
        // The newest timing sample is at now - 10 s.
        val sampleTs = now - 10_000L
        val tooFar = PhoneFix(sampleTs - 3 * 60_000L, fixLat, fixLon, 10.0, moving = false)
        val blurry = PhoneFix(sampleTs + 1_000L, fixLat, fixLon, 5_000.0, moving = false)
        val movingGap = PhoneFix(sampleTs - 30_000L, fixLat, fixLon, 10.0, moving = true)

        val detail = rig.detail(lteKey, listOf(tooFar, blurry, movingGap))

        assertThat(detail.claimedDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun withoutACellDataPositionTheDistanceCheckIsNotChecked() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, ta = 13)

        val detail = rig.detail(lteKey, listOf(nearFix))

        assertThat(detail.claimedDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    // ----- Samples.

    @Test
    fun theChannelCellIdentityAndBandComeFromTheStoredSamples() = runTest {
        val rig = rig()
        rig.sampleRun(nrKey, now - 20 * 60_000L, now - 10_000L, netType = NetType.NET_TYPE_NR_SA, arfcn = 632_628, pci = 301, band = "n78")

        val detail = rig.detail(nrKey)

        assertThat(detail.arfcn).isEqualTo(632_628)
        assertThat(detail.pci).isEqualTo(301)
        assertThat(detail.band).isEqualTo("n78")
    }

    @Test
    fun aUseThatAnotherCellClosedStillFindsItsOwnSamples() = runTest {
        val rig = rig()
        val other = CellKeys.global("lte", "001", "01", 1234L, 7777L)
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10 * 60_000L, arfcn = 1850, pci = 77, band = "B3", ta = 13)
        // The next cell starts 5 s after the last sample of the first one: its sample is the end of the use.
        rig.sampleRun(other, now - 10 * 60_000L + 5_000L, now - 10_000L, arfcn = 100, pci = 5, band = "B1")

        val detail = rig.detail(lteKey, listOf(PhoneFix(now - 10 * 60_000L, fixLat, fixLon, 10.0, moving = false)))

        assertThat(detail.arfcn).isEqualTo(1850)
        assertThat(detail.pci).isEqualTo(77)
        assertThat(detail.band).isEqualTo("B3")
        assertThat(detail.measuredDistanceM).isEqualTo(1016)
    }

    @Test
    fun aCellWithNoStoredSampleHasNoChannelAndNoMeasuredDistance() = runTest {
        val rig = rig()
        rig.cells.upsertSighting(CellSighting(now - 2 * DAY_MS, sim0, lteKey, CellRole.SERVING))

        val detail = rig.detail(lteKey)

        assertThat(detail.arfcn).isNull()
        assertThat(detail.pci).isNull()
        assertThat(detail.band).isNull()
        assertThat(detail.measuredDistanceM).isNull()
        assertThat(detail.result(TrustCheckKind.DISTANCE)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    // ----- Seen before.

    @Test
    fun aCellFirstSeenBeforeTodayPassesSeenBefore() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        rig.cells.upsertSighting(CellSighting(startOfToday - 3 * HOUR_MS, sim0, lteKey, CellRole.SERVING))

        assertThat(rig.detail(lteKey).result(TrustCheckKind.SEEN_BEFORE)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun aCellFirstSeenTodayIsNeutralNotAFailure() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        rig.cells.upsertSighting(CellSighting(now - HOUR_MS, sim0, lteKey, CellRole.SERVING))

        val detail = rig.detail(lteKey)

        assertThat(detail.result(TrustCheckKind.SEEN_BEFORE)).isEqualTo(CheckResult.FIRST_SEEN_TODAY)
        assertThat(detail.failedChecks).isEqualTo(0)
    }

    @Test
    fun anOldSightingStillCountsAfterMoreThanAHundredNewerOnes() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        rig.cells.upsertSighting(CellSighting(now - 5 * DAY_MS, sim0, lteKey, CellRole.SERVING))
        repeat(150) { i -> rig.cells.upsertSighting(CellSighting(startOfToday + i * 1_000L, sim0, lteKey, CellRole.SERVING)) }

        assertThat(rig.detail(lteKey).result(TrustCheckKind.SEEN_BEFORE)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun theTowerRecordShowsAnEarlierFirstSightingWhenNoSightingIsStored() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        rig.towers.upsertAll(
            listOf(TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 1234L, cid = 5678L, firstSeenMs = now - 3 * DAY_MS)),
        )

        assertThat(rig.detail(lteKey).result(TrustCheckKind.SEEN_BEFORE)).isEqualTo(CheckResult.PASS)
    }

    // ----- Neighbours.

    @Test
    fun anAdvertisedListDecidesTheNeighboursCheck() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        rig.samples.putNeighbourEvidence(lteKey, NeighbourEvidence(advertisedCount = 3))
        assertThat(rig.detail(lteKey).result(TrustCheckKind.NEIGHBOURS)).isEqualTo(CheckResult.PASS)

        rig.samples.putNeighbourEvidence(lteKey, NeighbourEvidence(advertisedCount = 0))
        assertThat(rig.detail(lteKey).result(TrustCheckKind.NEIGHBOURS)).isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun aMeasurementReportPassesAndNoDataIsNotChecked() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        assertThat(rig.detail(lteKey).result(TrustCheckKind.NEIGHBOURS)).isEqualTo(CheckResult.NOT_CHECKED)

        rig.samples.putNeighbourEvidence(lteKey, NeighbourEvidence(reportedCount = 4))
        assertThat(rig.detail(lteKey).result(TrustCheckKind.NEIGHBOURS)).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun theNeighbourCountIsTheLargestReportAndZeroForSampledCellsWithoutReports() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)
        // Samples of the cell and no neighbour report: the phone saw no neighbour then.
        assertThat(rig.detail(lteKey).neighbourCount).isEqualTo(0)

        rig.samples.putNeighbourEvidence(lteKey, NeighbourEvidence(reportedCount = 4))
        assertThat(rig.detail(lteKey).neighbourCount).isEqualTo(4)

        // An advertised list alone is no measured count.
        rig.samples.putNeighbourEvidence(lteKey, NeighbourEvidence(advertisedCount = 6))
        assertThat(rig.detail(lteKey).neighbourCount).isEqualTo(0)
    }

    // ----- Encryption and band.

    @Test
    fun encryptionIsALimitOnFiveGAndNotCheckedOnLte() = runTest {
        val rig = rig()
        rig.sampleRun(nrKey, now - 20 * 60_000L, now - 10_000L, netType = NetType.NET_TYPE_NR_SA)
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)

        assertThat(rig.detail(nrKey).result(TrustCheckKind.ENCRYPTION)).isEqualTo(CheckResult.UNAVAILABLE)
        assertThat(rig.detail(lteKey).result(TrustCheckKind.ENCRYPTION)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun aStrongEncryptionIncidentFailsTheEncryptionCheckAndAWeakOneDoesNot() = runTest {
        val rig = rig()
        rig.sampleRun(nrKey, now - 20 * 60_000L, now - 10_000L, netType = NetType.NET_TYPE_NR_SA)
        val base = DesignSeed.attackIncident()
        val cell = checkNotNull(CellKeys.toProto(nrKey))
        rig.incidents.upsert(base.copy(type = IncidentType.ENCRYPTION_OFF, verdict = Verdict.INFO, cells = listOf(cell)))
        assertThat(rig.detail(nrKey).result(TrustCheckKind.ENCRYPTION)).isEqualTo(CheckResult.UNAVAILABLE)

        rig.incidents.upsert(
            base.copy(id = dev.nightjar.mast.core.api.model.detection.IncidentId(0), type = IncidentType.ENCRYPTION_OFF, verdict = Verdict.LIKELY_ATTACK, cells = listOf(cell)),
        )
        assertThat(rig.detail(nrKey).result(TrustCheckKind.ENCRYPTION)).isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun theCheckListHasNoBandRowBecauseNoDataSaysWhichBandsACarrierUses() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L, band = "B3")

        val kinds = rig.detail(lteKey).checks.map { it.kind }

        assertThat(kinds).containsExactly(
            TrustCheckKind.SEEN_BEFORE,
            TrustCheckKind.DISTANCE,
            TrustCheckKind.NEIGHBOURS,
            TrustCheckKind.ENCRYPTION,
        ).inOrder()
    }

    @Test
    fun aKeyThatIsNotACellKeyGivesNothing() = runTest {
        val rig = rig()

        assertThat(rig.reader().tower("not a key").first()).isNull()
    }

    // ----- The list.

    @Test
    fun theListReadsRecordsAndCellDataPositionsInTwoBatches() = runTest {
        val rig = rig()
        val keys = (1L..3L).map { CellKeys.global("lte", "001", "01", 1234L, 5000L + it) }
        keys.forEachIndexed { i, key ->
            rig.sampleRun(key, now - 60 * 60_000L + i * 60_000L, now - 50 * 60_000L + i * 60_000L)
            rig.addDatabaseTower(NetType.NET_TYPE_LTE, 5000L + i + 1)
        }

        val list = rig.reader().towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()

        assertThat(list.map { it.tower.cellKey }).containsExactlyElementsIn(keys).inOrder()
        assertThat(list.all { it.lat != null && it.lon != null }).isTrue()
        assertThat(rig.towers.batchCalls).isEqualTo(2)
    }

    @Test
    fun theNewFilterKeepsCellsFirstSeenInTheSpanEvenWithManyOlderSightings() = runTest {
        val rig = rig()
        val oldKey = lteKey
        val freshKey = CellKeys.global("lte", "001", "01", 1234L, 4242L)
        rig.sampleRun(oldKey, now - 60 * 60_000L, now - 50 * 60_000L)
        rig.sampleRun(freshKey, now - 40 * 60_000L, now - 30 * 60_000L)
        rig.cells.upsertSighting(CellSighting(startOfToday - 4 * DAY_MS, sim0, oldKey, CellRole.SERVING))
        repeat(150) { i -> rig.cells.upsertSighting(CellSighting(startOfToday + i * 1_000L, sim0, oldKey, CellRole.SERVING)) }
        rig.cells.upsertSighting(CellSighting(now - 40 * 60_000L, sim0, freshKey, CellRole.SERVING))

        val list = rig.reader().towers(TowerFilter.NEW, TimeSpan(startOfToday, now)).first()

        assertThat(list.map { it.tower.cellKey }).containsExactly(freshKey)
    }

    // ----- The state of a tower.

    /** One sighting of [key] on each of the days before today in [daysAgo], with no position fix. */
    private suspend fun Rig.sightOnDays(key: String, vararg daysAgo: Int) {
        for (d in daysAgo) cells.upsertSighting(CellSighting(startOfToday - d * DAY_MS + HOUR_MS, sim0, key, CellRole.SERVING))
    }

    private suspend fun Rig.markUser(key: String, stage: String) = towers.upsertAll(
        listOf(TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 1234L, cid = 5678L, trust = "{\"user\":\"$stage\"}")),
    )

    private suspend fun Rig.alertOn(key: String, verdict: Verdict, vararg classes: SignalClass) {
        val signals = classes.mapIndexed { i, c -> testFinding(c, "signal-$i", key) }
        incidents.upsert(testIncident(verdict, listOf(key), signals))
    }

    @Test
    fun aTowerSeenOnThreeCalendarDaysWithoutAnyPositionFixIsKnown() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 3, 2, 1)

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.KNOWN)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(detail.trustReason).isEqualTo(TrustReason.FAMILIAR)
        assertThat(detail.seenDays).isEqualTo(3)
    }

    @Test
    fun aTowerSeenOnTwoDaysIsNewAndManySightingsOnOneDayCountOnce() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 1)
        repeat(40) { i -> rig.cells.upsertSighting(CellSighting(startOfToday + i * 1_000L, sim0, lteKey, CellRole.SERVING)) }

        val detail = rig.detail(lteKey)

        assertThat(detail.seenDays).isEqualTo(2)
        assertThat(detail.tower.state).isEqualTo(TowerState.NEW)
        assertThat(detail.trustReason).isEqualTo(TrustReason.NEW_CELL)
    }

    @Test
    fun aTowerThePhoneNeverSawHasNoState() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 20 * 60_000L, now - 10_000L)

        val detail = rig.detail(nrKey)

        assertThat(detail.tower.state).isNull()
        assertThat(detail.trustReason).isEqualTo(TrustReason.NOT_SEEN)
    }

    @Test
    fun oneStrongSignalMakesTheTowerSuspect() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.alertOn(lteKey, Verdict.WORTH_A_LOOK, SignalClass.STRONG)

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.SUSPECT)
        assertThat(detail.trustReason).isEqualTo(TrustReason.SUSPECT_EVIDENCE)
    }

    @Test
    fun strongAndMediumSignalsMakeTheTowerUntrusted() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.alertOn(lteKey, Verdict.LIKELY_ATTACK, SignalClass.STRONG, SignalClass.MEDIUM)

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(detail.trustReason).isEqualTo(TrustReason.LINKED_INCIDENT)
    }

    @Test
    fun anInfoIncidentDoesNotChangeTheState() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.alertOn(lteKey, Verdict.INFO, SignalClass.STRONG, SignalClass.STRONG)

        assertThat(rig.detail(lteKey).tower.state).isEqualTo(TowerState.KNOWN)
    }

    @Test
    fun theStoredAppMarkKeepsTheTowerUntrustedWhenNoEvidenceIsLeftAndShowsItsArea() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 5, 4, 3)
        val area = AreaKey.gps(42.605, -5.603)
        rig.states.markUntrustedByApp(lteKey, area, now - DAY_MS)

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(detail.trustReason).isEqualTo(TrustReason.APP_UNTRUSTED)
        assertThat(detail.stateAreaKey).isEqualTo(area)
    }

    @Test
    fun theUsersTrustedMarkWinsOverTheAppMarkAndOverEvidence() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 1)
        rig.alertOn(lteKey, Verdict.LIKELY_ATTACK, SignalClass.STRONG, SignalClass.STRONG)
        rig.states.markUntrustedByApp(lteKey, null, now - DAY_MS)
        rig.markUser(lteKey, "trusted")

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.KNOWN)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.USER)
        assertThat(detail.trustReason).isEqualTo(TrustReason.USER_TRUSTED)
    }

    @Test
    fun theUsersUntrustedMarkWinsOverAKnownTower() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.markUser(lteKey, "untrusted")

        val detail = rig.detail(lteKey)

        assertThat(detail.tower.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.USER)
        assertThat(detail.stateAreaKey).isNull()
    }

    @Test
    fun theListCarriesTheStateOfEachTower() = runTest {
        val rig = rig()
        val known = CellKeys.global("lte", "001", "01", 1234L, 6001L)
        val fresh = CellKeys.global("lte", "001", "01", 1234L, 6002L)
        val bad = CellKeys.global("lte", "001", "01", 1234L, 6003L)
        rig.sampleRun(known, now - 60 * 60_000L, now - 50 * 60_000L)
        rig.sampleRun(fresh, now - 45 * 60_000L, now - 40 * 60_000L)
        rig.sampleRun(bad, now - 35 * 60_000L, now - 30 * 60_000L)
        rig.sightOnDays(known, 3, 2, 1)
        rig.sightOnDays(fresh, 1)
        rig.states.markUntrustedByApp(bad, null, now - 1_000L)

        val list = rig.reader().towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()

        assertThat(list.associate { it.tower.cellKey to it.tower.state })
            .containsExactly(known, TowerState.KNOWN, fresh, TowerState.NEW, bad, TowerState.UNTRUSTED)
        assertThat(list.single { it.tower.cellKey == bad }.trustReason).isEqualTo(TrustReason.APP_UNTRUSTED)
    }

    // ----- One evidence source, one grouped read of the days.

    /** A cell store that counts how the calendar days are read. */
    private class CountingCells(private val inner: CellStore) : CellStore by inner {
        var singleDayReads = 0
        var groupedDayReads = 0

        override suspend fun seenDays(cellKey: String): Int {
            singleDayReads++
            return inner.seenDays(cellKey)
        }

        override suspend fun seenDaysOf(cellKeys: Collection<String>): Map<String, Int> {
            groupedDayReads++
            return inner.seenDaysOf(cellKeys)
        }
    }

    @Test
    fun theListReadsTheDaysOfAllItsTowersWithOneGroupedRead() = runTest {
        val rig = rig()
        val keys = (1L..5L).map { CellKeys.global("lte", "001", "01", 1234L, 7000L + it) }
        keys.forEachIndexed { i, key ->
            rig.sampleRun(key, now - 60 * 60_000L + i * 60_000L, now - 50 * 60_000L + i * 60_000L)
        }
        rig.sightOnDays(keys[0], 3, 2, 1)
        val counting = CountingCells(rig.cells)

        val list = rig.reader(cellStore = counting).towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()

        assertThat(list).hasSize(5)
        assertThat(counting.groupedDayReads).isEqualTo(1)
        assertThat(counting.singleDayReads).isEqualTo(0)
        assertThat(list.first { it.tower.cellKey == keys[0] }.tower.state).isEqualTo(TowerState.KNOWN)
        assertThat(list.first { it.tower.cellKey == keys[1] }.tower.state).isEqualTo(TowerState.NEW)
    }

    @Test
    fun theListCountsTheAlertIncidentsOutsideItsSpanLikeTheTowerScreenDoes() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 60 * 60_000L, now - 50 * 60_000L)
        rig.sightOnDays(lteKey, 5, 4, 3)
        // The incident started long before the span of the list (testIncident starts at time 1 000).
        rig.alertOn(lteKey, Verdict.LIKELY_ATTACK, SignalClass.STRONG, SignalClass.MEDIUM)

        val list = rig.reader().towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()
        val detail = rig.detail(lteKey)

        assertThat(list.single().tower.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(list.single().tower.state).isEqualTo(detail.tower.state)
        assertThat(list.single().trustReason).isEqualTo(detail.trustReason)
    }

    @Test
    fun aUserDecisionHidesTheOlderEvidenceInTheListAndOnTheScreen() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 60 * 60_000L, now - 50 * 60_000L)
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.alertOn(lteKey, Verdict.LIKELY_ATTACK, SignalClass.STRONG, SignalClass.MEDIUM)
        rig.states.recordUserDecision(lteKey, now - HOUR_MS)

        val list = rig.reader().towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()
        val detail = rig.detail(lteKey)

        assertThat(list.single().tower.state).isEqualTo(TowerState.KNOWN)
        assertThat(detail.tower.state).isEqualTo(TowerState.KNOWN)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(detail.trustReason).isEqualTo(TrustReason.FAMILIAR)
    }

    @Test
    fun evidenceThatIsNewerThanTheUserDecisionCountsAgain() = runTest {
        val rig = rig()
        rig.sampleRun(lteKey, now - 60 * 60_000L, now - 50 * 60_000L)
        rig.sightOnDays(lteKey, 5, 4, 3)
        rig.states.recordUserDecision(lteKey, now - 2 * HOUR_MS)
        val newer = now - HOUR_MS
        rig.incidents.upsert(
            testIncident(
                Verdict.LIKELY_ATTACK,
                listOf(lteKey),
                listOf(
                    testFinding(SignalClass.STRONG, "late-1", lteKey, tsEpochMs = newer),
                    testFinding(SignalClass.STRONG, "late-2", lteKey, tsEpochMs = newer),
                ),
                startMs = newer,
            ),
        )

        val list = rig.reader().towers(TowerFilter.ALL, TimeSpan(startOfToday, now)).first()
        val detail = rig.detail(lteKey)

        assertThat(list.single().tower.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(detail.tower.state).isEqualTo(TowerState.UNTRUSTED)
    }

    @Test
    fun aUserDecisionRowAloneNeverGivesAState() = runTest {
        val rig = rig()
        rig.sightOnDays(lteKey, 1)
        rig.states.recordUserDecision(lteKey, now - HOUR_MS)

        val detail = rig.detail(lteKey)

        // The row is a time, not a mark: the state comes from the days and the evidence.
        assertThat(detail.tower.state).isEqualTo(TowerState.NEW)
        assertThat(detail.tower.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(detail.stateAreaKey).isNull()
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
    }
}
