package dev.nightjar.mast.downloader.report

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import kotlinx.coroutines.test.runTest
import org.junit.Test

class YourDataSummaryTest {

    private val packs = FakeDataPackDao()
    private val logs = FakeDownloadLogDao()

    private fun reader() = YourDataSummaryReader(
        packs = packs,
        log = DownloadLogRepository(logs, { NOW_MS }),
    )

    private fun pack(kind: String, key: String, version: Int, size: Long, installedMs: Long, state: String = "active") =
        DataPackRow(
            kind = kind,
            packKey = key,
            version = version,
            sha256 = "0".repeat(64),
            sizeBytes = size,
            path = "/tiles/$key.mbtiles",
            state = state,
            installedMs = installedMs,
        )

    private fun box(kind: String = "wide") = TileBoxRow(
        west = 77.0,
        south = 12.0,
        east = 77.5,
        north = 12.5,
        zmin = 10,
        zmax = 14,
        kind = kind,
        tileCount = 10,
        state = "complete",
        createdMs = NOW_MS,
    )

    @Test
    fun aPartThatIsNotReadYetIsNotKnown() {
        val summary = YourDataSummaryReader.build(rows = null, scan = null)

        assertThat(summary.packsKnown).isFalse()
        assertThat(summary.upload).isEqualTo(UploadProof.NOT_KNOWN)
        assertThat(summary.showsNothingUploaded).isFalse()
    }

    @Test
    fun theLastUpdateOfEachKindIsItsNewestPack() {
        val rows = listOf(
            pack("tiles_box", "tiles:box:1", 1, 100, installedMs = 10),
            pack("tiles_box", "tiles:box:2", 3, 200, installedMs = 30),
            pack("auto_box", "tiles:box:3", 2, 300, installedMs = 20),
        )

        val summary = YourDataSummaryReader.build(rows, scan = null)

        assertThat(summary.lastUpdates).containsExactly(
            DataKindUpdate("tiles_box", 3, 30),
            DataKindUpdate("auto_box", 2, 20),
        ).inOrder()
        assertThat(summary.installedBytes).isEqualTo(600)
        assertThat(
            summary.packs.map {
                it.packKey
            },
        ).containsExactly("tiles:box:3", "tiles:box:1", "tiles:box:2").inOrder()
    }

    @Test
    fun thePackListIsCappedAndCountsWhatItLeavesOut() {
        val rows = (1..YourDataSummaryReader.MAX_PACKS + 5).map {
            pack("tiles_box", "tiles:box:$it", 1, Long.MAX_VALUE / 100, installedMs = it.toLong())
        }

        val summary = YourDataSummaryReader.build(rows, scan = null)

        assertThat(summary.packs).hasSize(YourDataSummaryReader.MAX_PACKS)
        assertThat(summary.packsOmitted).isEqualTo(5)
        assertThat(summary.installedBytes).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun theUploadProofFollowsTheLogScan() {
        val clean = LogScan(emptyMap(), requests = 3, bytesOut = 0, sentNonGet = 0, atMs = NOW_MS)
        val bytesSent = clean.copy(bytesOut = 1)
        val postSent = clean.copy(sentNonGet = 1)

        assertThat(YourDataSummaryReader.build(emptyList(), clean).upload).isEqualTo(UploadProof.NOTHING_UPLOADED)
        assertThat(YourDataSummaryReader.build(emptyList(), bytesSent).upload).isEqualTo(UploadProof.UPLOAD_FOUND)
        assertThat(YourDataSummaryReader.build(emptyList(), postSent).upload).isEqualTo(UploadProof.UPLOAD_FOUND)
    }

    @Test
    fun theSummaryFillsInFromTheDevice() = runTest {
        val boxId = packs.insertBox(box())
        packs.insertPack(pack("tiles_box", LegacyTileBoxes.packKey(boxId), 2, 4_096, installedMs = NOW_MS - 1_000))
        logs.insert(logRow(daysAgo = 1.0))

        reader().summary().test {
            var summary = awaitItem()
            while (!summary.packsKnown || summary.upload == UploadProof.NOT_KNOWN) {
                summary = awaitItem()
            }
            assertThat(summary.packs.single().sizeBytes).isEqualTo(4_096)
            assertThat(summary.lastUpdates.single().version).isEqualTo(2)
            assertThat(summary.upload).isEqualTo(UploadProof.NOTHING_UPLOADED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aPackThatIsNotActiveIsNotInstalled() = runTest {
        val boxId = packs.insertBox(box())
        packs.insertPack(pack("tiles_box", LegacyTileBoxes.packKey(boxId), 1, 100, NOW_MS, state = "rejected"))

        reader().summary().test {
            var summary = awaitItem()
            while (!summary.packsKnown) summary = awaitItem()
            assertThat(summary.packs).isEmpty()
            assertThat(summary.installedBytes).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
