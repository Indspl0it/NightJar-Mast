package dev.nightjar.mast.core.api.model.entity

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

class EntityModelTest {

    private val sim0 = SimSlot(0)
    private val cellKey = "lte:001-01:1:256"
    private val sha = "0".repeat(64)

    @Test
    fun everyEntityTypeExistsInTheEntityPackage() {
        val names = listOf(
            "RawEventRef", "CellSighting", "BaselineSnapshot", "JournalRecord", "BackupManifest",
            "CellSample", "TowerRecord", "TwoGPresenceRecord", "WifiFamiliarRecord", "DownloadLogEntry",
        )
        names.forEach { Class.forName("dev.nightjar.mast.core.api.model.entity.$it") }
        Class.forName("dev.nightjar.mast.core.api.model.policy.PolicyState")
    }

    @Test
    fun thereIsNoContextNoteRecord() {
        assertFailsWith<ClassNotFoundException> {
            Class.forName("dev.nightjar.mast.core.api.model.entity.ContextNoteRecord")
        }
    }

    @Test
    fun rawEventRefHoldsBootAndFrameNumber() {
        val ref = RawEventRef(bootId = "boot-1", rawRef = 7L)

        assertThat(ref.bootId).isEqualTo("boot-1")
        assertThat(ref.rawRef).isEqualTo(7L)
        assertFailsWith<IllegalArgumentException> { RawEventRef("", 1L) }
        assertFailsWith<IllegalArgumentException> { RawEventRef("boot-1", -1L) }
    }

    @Test
    fun cellSightingHoldsItsKeyFields() {
        val sighting = CellSighting(
            tsMs = 1L,
            sim = sim0,
            cellKey = cellKey,
            role = CellRole.SERVING,
            rsrp = -95.0,
        )

        assertThat(sighting.cellKey).isEqualTo(cellKey)
        assertThat(sighting.role).isEqualTo(CellRole.SERVING)
        assertThat(sighting.sim).isEqualTo(sim0)
        assertFailsWith<IllegalArgumentException> {
            CellSighting(tsMs = 1L, sim = null, cellKey = "", role = CellRole.NEIGHBOUR)
        }
        assertFailsWith<IllegalArgumentException> {
            CellSighting(tsMs = 1L, sim = null, cellKey = "NET_TYPE_LTE:001-01:1:256", role = CellRole.NEIGHBOUR)
        }
        assertFailsWith<IllegalArgumentException> {
            CellSighting(tsMs = 1L, sim = null, cellKey = cellKey, role = CellRole.NEIGHBOUR, lat = 1.0)
        }
    }

    @Test
    fun cellRoleKeysRoundTrip() {
        assertThat(CellRole.entries.map { it.key }).containsExactly("serving", "neighbour")
        CellRole.entries.forEach { assertThat(CellRole.fromKey(it.key)).isEqualTo(it) }
        assertThat(CellRole.fromKey("other")).isNull()
    }

    @Test
    fun baselineSnapshotDefaultsToAllAreasAndAllTimes() {
        val snapshot = BaselineSnapshot(
            sim = sim0,
            plmn = "001-01",
            metric = "si_rereads_per_hour",
            stats = mapOf("mean" to 2.5),
            learningState = "learning",
            learningDays = 3,
            updatedMs = 9L,
        )

        assertThat(snapshot.areaKey).isEmpty()
        assertThat(snapshot.bin).isEqualTo(BaselineSnapshot.GLOBAL_BIN)
        assertThat(snapshot.stats).containsEntry("mean", 2.5)
        assertFailsWith<IllegalArgumentException> { snapshot.copy(learningDays = -1) }
        assertFailsWith<IllegalArgumentException> { snapshot.copy(bin = -2) }
    }

    @Test
    fun journalRecordHoldsWhatARevertNeeds() {
        val record = journal(state = JournalState.COMMITTED, committedMs = 20L)

        assertThat(record.txnId).isEqualTo(TxnId(1L))
        assertThat(record.prevValue).isEqualTo("01")
        assertThat(record.newValue).isEqualTo("00")
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun journalRecordRejectsAPreviousValueWhenTheItemWasAbsent() {
        assertFailsWith<IllegalArgumentException> { journal().copy(prevAbsent = true) }
        val absent = journal().copy(prevAbsent = true, prevValue = null)
        assertThat(absent.prevAbsent).isTrue()
    }

    @Test
    fun journalRecordStatesNeedTheirTimesAndReasons() {
        assertFailsWith<IllegalArgumentException> { journal(state = JournalState.COMMITTED) }
        assertFailsWith<IllegalArgumentException> { journal(state = JournalState.REVERTED) }
        assertFailsWith<IllegalArgumentException> { journal(state = JournalState.ABORTED) }
        val aborted = journal().copy(state = JournalState.ABORTED, abortReason = "emergency")
        assertThat(aborted.abortReason).isEqualTo("emergency")
    }

    @Test
    fun journalRecordValuesMustBeLowerCaseHexBytes() {
        assertFailsWith<IllegalArgumentException> { journal().copy(prevValue = "0") }
        assertFailsWith<IllegalArgumentException> { journal().copy(newValue = "AB") }
        assertFailsWith<IllegalArgumentException> { journal().copy(readback = "zz") }
        val valid = journal().copy(prevValue = "", newValue = "0a1b", readback = "0a1b")
        assertThat(valid.readback).isEqualTo("0a1b")
    }

    @Test
    fun journalRecordCannotRevertItself() {
        assertFailsWith<IllegalArgumentException> { journal().copy(revertOf = TxnId(1L)) }
        val revert = journal().copy(txnId = TxnId(2L), revertOf = TxnId(1L))
        assertThat(revert.revertOf).isEqualTo(TxnId(1L))
    }

    @Test
    fun backupManifestNeedsAValidHashAndSize() {
        val backup = BackupManifest(
            partition = "modemst1",
            sha256 = sha,
            sizeBytes = 1_024L,
            tsMs = 1L,
            location = "backups/modemst1.bin",
        )

        assertThat(backup.id).isEqualTo(0L)
        assertThat(backup.verifiedMs).isNull()
        assertFailsWith<IllegalArgumentException> { backup.copy(sha256 = "ABC") }
        assertFailsWith<IllegalArgumentException> { backup.copy(sha256 = "A".repeat(64)) }
        assertFailsWith<IllegalArgumentException> { backup.copy(sizeBytes = -1L) }
        assertFailsWith<IllegalArgumentException> { backup.copy(partition = "") }
    }

    @Test
    fun cellSampleBelongsToOneSim() {
        val sample = CellSample(
            tsMs = 1L,
            sim = sim0,
            netType = NetType.NET_TYPE_LTE,
            rsrp = -100.0,
            screenOn = true,
        )

        assertThat(sample.netType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(sample.screenOn).isTrue()
        assertFailsWith<IllegalArgumentException> { sample.copy(sim = SimSlot.DEVICE) }
    }

    @Test
    fun cellSampleAcceptsOnlyACanonicalCellKeyOrNone() {
        val sample = CellSample(tsMs = 1L, sim = sim0, netType = NetType.NET_TYPE_LTE, screenOn = false)

        assertThat(sample.cellKey).isNull()
        assertThat(sample.copy(cellKey = cellKey).cellKey).isEqualTo(cellKey)
        assertThat(sample.copy(cellKey = "lte:local:100:7").cellKey).isEqualTo("lte:local:100:7")
        assertFailsWith<IllegalArgumentException> { sample.copy(cellKey = "") }
        assertFailsWith<IllegalArgumentException> { sample.copy(cellKey = "NET_TYPE_LTE:001-01:1:256") }
        assertFailsWith<IllegalArgumentException> { sample.copy(cellKey = "lte:001-01:01:256") }
    }

    @Test
    fun towerRecordHoldsItsCellIdentity() {
        val tower = TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 1L, cid = 256L)

        assertThat(tower.radio).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(tower.cid).isEqualTo(256L)
        assertFailsWith<IllegalArgumentException> { tower.copy(mcc = 1_000) }
        assertFailsWith<IllegalArgumentException> { tower.copy(cid = -1L) }
        assertFailsWith<IllegalArgumentException> { tower.copy(lat = 1.0) }
    }

    @Test
    fun twoGPresenceRecordIsKeyedByNetworkAndPlace() {
        val record = TwoGPresenceRecord(
            plmn = "001-01",
            placeKey = "place-1",
            daysSeen = 3,
            firstDay = 10L,
            lastDay = 12L,
            sibGeranSeen = true,
        )

        assertThat(record.plmn).isEqualTo("001-01")
        assertThat(record.placeKey).isEqualTo("place-1")
        assertThat(record.lastIncidentMs).isNull()
        assertFailsWith<IllegalArgumentException> { record.copy(placeKey = "") }
        assertFailsWith<IllegalArgumentException> { record.copy(daysSeen = -1) }
        assertFailsWith<IllegalArgumentException> { record.copy(firstDay = 13L) }
    }

    @Test
    fun wifiNetworkIsFamiliarFromThreeSeparateDays() {
        val record = WifiFamiliarRecord(bssidHash = "b1", ssidHash = "s1", daysSeen = 2, firstDay = 1L, lastDay = 2L)

        assertThat(WifiFamiliarRecord.FAMILIAR_DAYS).isEqualTo(3)
        assertThat(record.familiar).isFalse()
        assertThat(record.copy(daysSeen = 3, lastDay = 3L).familiar).isTrue()
        assertFailsWith<IllegalArgumentException> { record.copy(firstDay = 5L) }
    }

    @Test
    fun downloadLogEntryRecordsAllowedAndBlockedRequests() {
        val entry = DownloadLogEntry(
            tsMs = 1L,
            jobId = "job-1",
            purpose = "map_region",
            host = "example.org",
            path = "/tiles/1/0/0.png",
            bytesIn = 512L,
        )

        assertThat(entry.method).isEqualTo("GET")
        assertThat(entry.bytesOut).isEqualTo(0L)
        assertThat(entry.blocked).isFalse()
        assertThat(entry.copy(blockedReason = "host_not_allowed").blocked).isTrue()
        assertFailsWith<IllegalArgumentException> { entry.copy(bytesIn = -1L) }
        assertFailsWith<IllegalArgumentException> { entry.copy(host = "") }
    }

    private fun journal(
        state: JournalState = JournalState.BEGUN,
        committedMs: Long? = null,
    ): JournalRecord = JournalRecord(
        txnId = TxnId(1L),
        featureId = "block_2g",
        actionId = "set_net_type_mask",
        mechanism = "qmi",
        target = "nas.mode_pref",
        sim = sim0,
        prevValue = "01",
        newValue = "00",
        state = state,
        trigger = "level",
        begunMs = 10L,
        committedMs = committedMs,
    )
}
