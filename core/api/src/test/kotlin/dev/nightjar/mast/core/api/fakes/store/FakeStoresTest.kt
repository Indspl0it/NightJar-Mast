package dev.nightjar.mast.core.api.fakes.store

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.testFinding
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.AnalyzerCheckpoint
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

/** Behaviour of the in-memory store fakes. Every identifier is synthetic (test network 001-01). */
class FakeStoresTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    // ---- Events ------------------------------------------------------------------------------

    private fun event(seq: Long, wallMs: Long, sim: Int = 0) = NormalizedEvent(seq = seq, sim = sim, ts_wall_ms = wallMs)

    @Test
    fun eventsAppendOncePerSeqAndPageInOrder() = runTest {
        val store = FakeEventStore()
        store.appendBatch(listOf(event(3, 30), event(1, 10), event(2, 20)))
        store.appendBatch(listOf(event(2, 99)))

        assertThat(store.all.map { it.seq }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(store.all[1].ts_wall_ms).isEqualTo(20L)
        assertThat(store.bySeqRange(2, 3, 10).map { it.seq }).containsExactly(2L, 3L).inOrder()
        assertThat(store.bySeqRange(3, 2, 10)).isEmpty()
        assertThat(store.bySeqRange(1, 3, 1).map { it.seq }).containsExactly(1L)
        assertThat(store.maxSeq()).isEqualTo(3L)
        assertFailsWith<IllegalArgumentException> { store.bySeqRange(1, 3, 0) }
    }

    @Test
    fun anEmptyEventStoreHasNoMaxSeq() = runTest {
        assertThat(FakeEventStore().maxSeq()).isNull()
    }

    @Test
    fun eventQueriesFilterByTimeSimAndCursor() = runTest {
        val store = FakeEventStore()
        store.appendBatch(listOf(event(1, 10, 0), event(2, 20, 1), event(3, 30, 0), event(4, 40, -1)))

        assertThat(store.query(EventQuery(fromWallMs = 15, toWallMs = 35)).map { it.seq }).containsExactly(2L, 3L)
        assertThat(store.query(EventQuery(0, 100, sims = setOf(sim0))).map { it.seq }).containsExactly(1L, 3L)
        assertThat(store.query(EventQuery(0, 100, sims = setOf(SimSlot.DEVICE))).map { it.seq }).containsExactly(4L)
        assertThat(store.query(EventQuery(0, 100, afterSeq = 2)).map { it.seq }).containsExactly(3L, 4L)
        assertThat(store.query(EventQuery(0, 100, limit = 2)).map { it.seq }).containsExactly(1L, 2L)
    }

    @Test
    fun anEventWithABadSimNumberNeverMatchesASimFilter() = runTest {
        val store = FakeEventStore()
        store.appendBatch(listOf(event(1, 10, -7)))

        assertThat(store.query(EventQuery(0, 100, sims = setOf(sim0, SimSlot.DEVICE)))).isEmpty()
        assertThat(store.query(EventQuery(0, 100)).map { it.seq }).containsExactly(1L)
    }

    @Test
    fun purgeKeepsEvidenceAndNewerEvents() = runTest {
        val store = FakeEventStore()
        store.appendBatch(listOf(event(1, 10), event(2, 20), event(3, 30)))
        store.keepAsEvidence(listOf(1L))

        assertThat(store.purgeBefore(25)).isEqualTo(1)
        assertThat(store.all.map { it.seq }).containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun rawBytesAreCopiedInAndOut() = runTest {
        val store = FakeEventStore()
        val ref = RawEventRef("boot-1", 7L)
        val bytes = byteArrayOf(1, 2, 3)
        store.putRaw(ref, bytes)
        bytes[0] = 9

        val out = store.resolveRaw(ref)
        assertThat(out).isEqualTo(byteArrayOf(1, 2, 3))
        checkNotNull(out)[1] = 9
        assertThat(store.resolveRaw(ref)).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(store.resolveRaw(RawEventRef("boot-1", 8L))).isNull()
    }

    // ---- Incidents ---------------------------------------------------------------------------

    private fun incident(id: Long = 0, startMs: Long = 1_000, open: Boolean = true) = Incident(
        id = IncidentId(id),
        type = IncidentType.ENCRYPTION_OFF,
        verdict = Verdict.WORTH_A_LOOK,
        verdictBeforeGates = Verdict.WORTH_A_LOOK,
        sims = setOf(sim0),
        cells = emptyList(),
        startNs = 0,
        endNs = 0,
        startEpochMs = startMs,
        endEpochMs = startMs,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun upsertAssignsIdsAndKeepsGivenOnes() = runTest {
        val store = FakeIncidentStore()

        val a = store.upsert(incident())
        val b = store.upsert(incident(id = 10))
        val c = store.upsert(incident())

        assertThat(a).isEqualTo(IncidentId(1))
        assertThat(b).isEqualTo(IncidentId(10))
        assertThat(c).isEqualTo(IncidentId(11))
        assertFailsWith<IllegalArgumentException> { store.upsert(incident(id = -1)) }
    }

    @Test
    fun findingsAreAddedOnceAndUnknownIncidentsAreIgnored() = runTest {
        val store = FakeIncidentStore()
        val id = store.upsert(incident())
        val finding = testFinding()

        store.addFindings(id, listOf(finding, finding))
        store.addFindings(id, listOf(finding))
        store.addFindings(IncidentId(99), listOf(finding))

        assertThat(store.get(id)?.signals).containsExactly(finding)
        assertThat(store.get(IncidentId(99))).isNull()
    }

    @Test
    fun observeOpenFollowsTheOpenFlag() = runTest {
        val store = FakeIncidentStore()
        store.observeOpen().test {
            assertThat(awaitItem()).isEmpty()
            val id = store.upsert(incident())
            assertThat(awaitItem().map { it.id }).containsExactly(id)
            store.upsert(checkNotNull(store.get(id)).copy(open = false))
            assertThat(awaitItem()).isEmpty()
        }
    }

    @Test
    fun listIsNewestFirstInsideTheWindow() = runTest {
        val store = FakeIncidentStore()
        store.upsert(incident(startMs = 100))
        store.upsert(incident(startMs = 300))
        store.upsert(incident(startMs = 200))

        assertThat(store.list(150, 400, 10).map { it.startEpochMs }).containsExactly(300L, 200L).inOrder()
        assertThat(store.list(0, 400, 1).map { it.startEpochMs }).containsExactly(300L)
        assertThat(store.list(400, 0, 10)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.list(0, 1, 0) }
    }

    @Test
    fun reviewAndUserVerdictUpdateOnlyKnownIncidents() = runTest {
        val store = FakeIncidentStore()
        val id = store.upsert(incident())

        store.markReviewed(id)
        store.setUserVerdict(id, UserVerdict.FALSE_ALARM)
        store.markReviewed(IncidentId(99))

        assertThat(store.get(id)?.reviewed).isTrue()
        assertThat(store.get(id)?.userVerdict).isEqualTo(UserVerdict.FALSE_ALARM)
        assertThat(store.all).hasSize(1)
    }

    // ---- Cells and samples -------------------------------------------------------------------

    private fun sighting(key: String, ts: Long, lat: Double? = null, lon: Double? = null) =
        CellSighting(tsMs = ts, sim = sim0, cellKey = key, role = CellRole.entries.first(), lat = lat, lon = lon)

    @Test
    fun sightingsAreKeyedAndReturnedNewestFirst() = runTest {
        val store = FakeCellStore()
        store.upsertSighting(sighting("lte:001-01:1:1", 10))
        store.upsertSighting(sighting("lte:001-01:1:1", 20))
        store.upsertSighting(sighting("lte:001-01:1:1", 20).copy(rsrp = -90.0))

        val rows = store.get("lte:001-01:1:1", 10)
        assertThat(rows.map { it.tsMs }).containsExactly(20L, 10L).inOrder()
        assertThat(rows.first().rsrp).isEqualTo(-90.0)
        assertThat(store.history("lte:001-01:1:1", 15, 25).map { it.tsMs }).containsExactly(20L)
        assertThat(store.history("lte:001-01:1:1", 25, 15)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.get("lte:001-01:1:1", 0) }
    }

    @Test
    fun aBoxQueryUsesTheNewestPositionOfEachCell() = runTest {
        val store = FakeCellStore()
        store.upsertSighting(sighting("lte:001-01:1:1", 10, lat = 10.0, lon = 10.0))
        store.upsertSighting(sighting("lte:001-01:1:1", 20, lat = 50.0, lon = 50.0))
        store.upsertSighting(sighting("lte:001-01:1:2", 30, lat = 11.0, lon = 11.0))
        store.upsertSighting(sighting("lte:001-01:1:3", 40))

        val box = GeoBox(west = 0.0, south = 0.0, east = 20.0, north = 20.0)
        assertThat(store.queryBox(box, 10).map { it.cellKey }).containsExactly("lte:001-01:1:2")
    }

    private fun sample(ts: Long, netType: NetType, rsrp: Double? = null, sim: SimSlot = sim0) =
        CellSample(tsMs = ts, sim = sim, netType = netType, rsrp = rsrp, screenOn = true)

    @Test
    fun rollupsSplitTimeByNetTypeInsideEachBucket() = runTest {
        val store = FakeSampleStore()
        store.appendSamples(
            listOf(
                sample(0, NetType.NET_TYPE_LTE, -100.0),
                sample(40, NetType.NET_TYPE_GSM, -80.0),
                sample(70, NetType.NET_TYPE_LTE, -90.0),
                sample(120, NetType.NET_TYPE_LTE),
                sample(10, NetType.NET_TYPE_GSM, sim = sim1),
            ),
        )

        val rollups = store.rollups(sim0, 0, 200, 100)

        assertThat(rollups.map { it.bucketStartMs }).containsExactly(0L, 100L).inOrder()
        val first = rollups[0]
        assertThat(first.samples).isEqualTo(3)
        assertThat(first.msByNetType).containsExactly("lte", 70L, "gsm", 30L)
        assertThat(first.medianRsrp).isEqualTo(-90.0)
        assertThat(rollups[1].medianRsrp).isNull()
        assertThat(store.rollups(sim0, 500, 600, 100)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.rollups(sim0, 0, 1, 0) }
    }

    @Test
    fun changeSamplesDropTheRepeatsOfTheTypeAndKeepTheFirstOfARange() = runTest {
        val store = FakeSampleStore()
        store.appendSamples(
            listOf(
                sample(10, NetType.NET_TYPE_LTE, -100.0),
                sample(20, NetType.NET_TYPE_LTE, -90.0),
                sample(30, NetType.NET_TYPE_GSM),
                sample(40, NetType.NET_TYPE_GSM, -70.0),
                sample(50, NetType.NET_TYPE_LTE),
            ),
        )

        assertThat(store.changeSamples(sim0, 0, 100).map { it.tsMs }).containsExactly(10L, 30L, 50L).inOrder()
        assertThat(store.changeSamples(sim0, 20, 40).map { it.tsMs }).containsExactly(20L, 30L).inOrder()
        assertThat(store.changeSamples(sim1, 0, 100)).isEmpty()
    }

    @Test
    fun aTypeFilterOfSummariesRunsBeforeTheLimit() = runTest {
        val store = FakeIncidentStore()
        val rare = store.upsert(incident(startMs = 1_000).copy(type = IncidentType.SIM_COMMAND))
        repeat(5) { store.upsert(incident(startMs = 2_000L + it)) }

        val found = store.listSummariesOfType(IncidentType.SIM_COMMAND, 0, 10_000, limit = 2)

        assertThat(found.map { it.id }).containsExactly(rare)
        assertThat(store.listSummaries(0, 10_000, 3).map { it.startEpochMs }).containsExactly(2_004L, 2_003L, 2_002L).inOrder()
        assertFailsWith<IllegalArgumentException> { store.listSummariesOfType(IncidentType.SIM_COMMAND, 0, 1, 0) }
    }

    @Test
    fun theAlertSummariesFilterInfoBeforeTheLimit() = runTest {
        val store = FakeIncidentStore()
        val alert = store.upsert(incident(startMs = 1_000))
        repeat(5) { store.upsert(incident(startMs = 2_000L + it).copy(verdict = Verdict.INFO)) }

        val found = store.listAlertSummaries(0, 10_000, limit = 1)

        assertThat(found.map { it.id }).containsExactly(alert)
        assertThat(store.listAlertSummaries(0, 500, limit = 3)).isEmpty()
        assertThat(store.listAlertSummaries(5, 1, limit = 3)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.listAlertSummaries(0, 1, 0) }
    }

    @Test
    fun theIncidentsOfOneCellAreFoundBySummary() = runTest {
        val store = FakeIncidentStore()
        val cell = requireNotNull(CellKeys.toProto("lte:001-01:1:2"))
        val named = store.upsert(incident(startMs = 1_000).copy(cells = listOf(cell)))
        store.upsert(incident(startMs = 2_000))

        val key = requireNotNull(CellKeys.fromProto(cell))

        assertThat(store.incidentsForCell(key, 5).map { it.id }).containsExactly(named)
        assertThat(store.incidentsForCell("lte:001-01:9:9", 5)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.incidentsForCell(key, 0) }
    }

    @Test
    fun theLastSampleBeforeATimeLooksBackFirstAnHourThenTheWholeLookBack() = runTest {
        val store = FakeSampleStore()
        val hour = 3_600_000L
        val day = 24 * hour
        store.appendSamples(listOf(sample(10 * hour, NetType.NET_TYPE_LTE), sample(20 * hour, NetType.NET_TYPE_GSM)))

        assertThat(store.lastSampleBefore(sim0, 20 * hour + 30 * 60_000L, day)?.tsMs).isEqualTo(20 * hour)
        // Nothing in the last hour: the whole look-back answers.
        assertThat(store.lastSampleBefore(sim0, 22 * hour, day)?.tsMs).isEqualTo(20 * hour)
        // The sample is older than the look-back.
        assertThat(store.lastSampleBefore(sim0, 22 * hour, hour)).isNull()
        assertThat(store.lastSampleBefore(sim0, 0, day)).isNull()
        assertThat(store.lastSampleBefore(sim1, 22 * hour, day)).isNull()
    }

    @Test
    fun samplesAreFilteredAndPurged() = runTest {
        val store = FakeSampleStore()
        store.appendSamples(listOf(sample(20, NetType.NET_TYPE_LTE), sample(10, NetType.NET_TYPE_LTE)))

        assertThat(store.samples(sim0, 0, 100).map { it.tsMs }).containsExactly(10L, 20L).inOrder()
        assertThat(store.samples(sim1, 0, 100)).isEmpty()
        assertThat(store.samples(sim0, 100, 0)).isEmpty()
        assertThat(store.purgeBefore(15)).isEqualTo(1)
        assertThat(store.samples(sim0, 0, 100).map { it.tsMs }).containsExactly(20L)
    }

    @Test
    fun theNetTypeKeyDropsThePrefix() {
        assertThat(FakeSampleStore.netTypeKey(NetType.NET_TYPE_NR_SA)).isEqualTo("nr_sa")
    }

    // ---- Baselines and analyzer state --------------------------------------------------------

    private fun baseline(sim: SimSlot, metric: String) = BaselineSnapshot(
        sim = sim,
        plmn = "001-01",
        metric = metric,
        stats = mapOf("mean" to 1.0),
        learningState = "learning",
        learningDays = 1,
        updatedMs = 0,
    )

    @Test
    fun baselinesResetOnlyForTheLinkedSim() = runTest {
        val store = FakeBaselineStore()
        store.put(baseline(sim0, "si_rereads_per_hour"))
        store.put(baseline(sim0, "reject_rate"))
        store.put(baseline(sim1, "si_rereads_per_hour"))
        store.linkIccidHash("hash-a", sim0)

        assertThat(store.forMetric(sim0, "si_rereads_per_hour")).hasSize(1)
        assertThat(store.resetForIccidHash("hash-unknown")).isEqualTo(0)
        assertThat(store.resetForIccidHash("hash-a")).isEqualTo(2)
        assertThat(store.get(sim0, "001-01", "si_rereads_per_hour", "", BaselineSnapshot.GLOBAL_BIN)).isNull()
        assertThat(store.forMetric(sim1, "si_rereads_per_hour")).hasSize(1)
        assertFailsWith<IllegalArgumentException> { store.linkIccidHash("", sim0) }
    }

    @Test
    fun analyzerCheckpointsAreKeyedAndDeletedPerAnalyzer() = runTest {
        val store = FakeAnalyzerStateStore()
        val a = AnalyzerCheckpoint("null_cipher", 1, sim0, byteArrayOf(1), lastSeq = 5, savedMs = 0)
        store.put(a)
        store.put(AnalyzerCheckpoint("null_cipher", 2, sim0, byteArrayOf(2), lastSeq = 6, savedMs = 0))
        store.put(AnalyzerCheckpoint("other", 1, sim0, byteArrayOf(3), lastSeq = 7, savedMs = 0))

        assertThat(store.get("null_cipher", 1, sim0)?.lastSeq).isEqualTo(5L)
        assertThat(store.get("null_cipher", 1, sim1)).isNull()
        assertThat(store.delete("null_cipher")).isEqualTo(2)
        assertThat(store.get("other", 1, sim0)).isNotNull()
    }

    // ---- Control stores ----------------------------------------------------------------------

    private val sha = "a".repeat(64)

    @Test
    fun backupsGetIdsAndTheLatestPerPartition() = runTest {
        val store = FakeBackupManifestStore()
        val first = store.add(BackupManifest(partition = "modemst1", sha256 = sha, sizeBytes = 1, tsMs = 10, location = "backups/1"))
        val second = store.add(BackupManifest(partition = "modemst1", sha256 = sha, sizeBytes = 1, tsMs = 20, location = "backups/2"))
        store.add(BackupManifest(partition = "fsg", sha256 = sha, sizeBytes = 1, tsMs = 30, location = "backups/3"))

        store.markVerified(first, 40)
        store.markExported(second, 50)
        store.markVerified(99, 60)

        assertThat(store.latest("modemst1")?.id).isEqualTo(second)
        assertThat(store.latest("modemst1")?.exportedMs).isEqualTo(50L)
        assertThat(store.latest("none")).isNull()
        assertThat(store.list().map { it.tsMs }).containsExactly(30L, 20L, 10L).inOrder()
        assertThat(store.list().single { it.id == first }.verifiedMs).isEqualTo(40L)
    }

    private fun download(ts: Long) = DownloadLogEntry(tsMs = ts, jobId = "j", purpose = "region", host = "example.org", path = "/r", bytesIn = 1)

    @Test
    fun downloadLogIsNewestFirstAndPurged() = runTest {
        val store = FakeDownloadLogStore()
        store.append(download(10))
        store.append(download(30))
        store.append(download(20))

        store.observe(2).test {
            assertThat(awaitItem().map { it.tsMs }).containsExactly(30L, 20L).inOrder()
            assertThat(store.purgeBefore(25)).isEqualTo(2)
            assertThat(awaitItem().map { it.tsMs }).containsExactly(30L)
        }
        assertThat(store.purgeBefore(0)).isEqualTo(0)
        assertFailsWith<IllegalArgumentException> { store.observe(0) }
    }

    @Test
    fun policyStateIsPerSimAndDesiredEntriesAreUnique() = runTest {
        val store = FakePolicyStateStore()
        store.put(PolicyState(sim = sim1, level = Level.GUARD, updatedMs = 1))
        store.put(PolicyState(sim = sim0, level = Level.WATCH, updatedMs = 2))

        assertThat(store.get(sim0)?.level).isEqualTo(Level.WATCH)
        store.observe().test {
            assertThat(awaitItem().map { it.sim }).containsExactly(sim0, sim1).inOrder()
        }

        val entry = DesiredStateEntry(sim = sim0, featureId = "block_2g", value = "on", source = "preset", computedMs = 0)
        store.replaceDesired(listOf(entry))
        assertThat(store.desired()).containsExactly(entry)
        assertFailsWith<IllegalArgumentException> { store.replaceDesired(listOf(entry, entry.copy(value = "off"))) }
        assertThat(store.desired()).containsExactly(entry)
    }

    @Test
    fun towersUpsertByKeyAndKeepTheirId() = runTest {
        val store = FakeTowerStore()
        val t = TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 1, cid = 1, lat = 10.0, lon = 10.0)
        store.upsertAll(listOf(t, t.copy(cid = 2)))
        store.upsertAll(listOf(t.copy(samples = 5)))

        assertThat(store.count()).isEqualTo(2L)
        val got = store.get(NetType.NET_TYPE_LTE, 1, 1, 1, 1)
        assertThat(got?.id).isEqualTo(1L)
        assertThat(got?.samples).isEqualTo(5)
        assertThat(store.queryBox(GeoBox(0.0, 0.0, 20.0, 20.0), 1).map { it.cid }).containsExactly(1L)
        assertThat(store.queryBox(GeoBox(30.0, 30.0, 40.0, 40.0), 10)).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.queryBox(GeoBox(0.0, 0.0, 1.0, 1.0), 0) }
    }

    @Test
    fun twoGPresenceCountsDistinctDays() = runTest {
        val store = FakeTwoGPresenceStore()
        store.markDay("001-01", "place-1", 5, sibGeranSeen = false)
        store.markDay("001-01", "place-1", 5, sibGeranSeen = true)
        val r = store.markDay("001-01", "place-1", 3, sibGeranSeen = false)

        assertThat(r.daysSeen).isEqualTo(2)
        assertThat(r.firstDay).isEqualTo(3L)
        assertThat(r.lastDay).isEqualTo(5L)
        assertThat(r.sibGeranSeen).isTrue()

        store.markIncident("001-01", "place-1", 99)
        store.markIncident("001-01", "place-unknown", 99)
        assertThat(store.get("001-01", "place-1")?.lastIncidentMs).isEqualTo(99L)
        assertThat(store.forPlace("place-unknown")).isEmpty()
        assertFailsWith<IllegalArgumentException> { store.markDay("001-01", "place-1", -1, false) }
    }

    @Test
    fun aRefusedTwoGRecordChangesNothing() = runTest {
        val store = FakeTwoGPresenceStore()

        assertFailsWith<IllegalArgumentException> { store.markDay("001-01", "", 1, false) }
        assertThat(store.forPlace("")).isEmpty()
    }

    @Test
    fun wifiFamiliarCountsDaysAndPurgesUnseen() = runTest {
        val store = FakeWifiFamiliarStore()
        store.markDay("bssid-hash-1", "ssid-hash-1", 1)
        store.markDay("bssid-hash-1", "ssid-hash-1", 1)
        store.markDay("bssid-hash-1", "ssid-hash-1", 4)
        store.markDay("bssid-hash-2", "ssid-hash-2", 2)

        assertThat(store.get("bssid-hash-1")?.daysSeen).isEqualTo(2)
        assertThat(store.purgeUnseenSince(3)).isEqualTo(1)
        assertThat(store.get("bssid-hash-2")).isNull()
        // A purged network starts again from zero days.
        assertThat(store.markDay("bssid-hash-2", "ssid-hash-2", 5).daysSeen).isEqualTo(1)
        assertFailsWith<IllegalArgumentException> { store.markDay("", "ssid-hash-1", 1) }
        assertThat(store.get("")).isNull()
    }
}
