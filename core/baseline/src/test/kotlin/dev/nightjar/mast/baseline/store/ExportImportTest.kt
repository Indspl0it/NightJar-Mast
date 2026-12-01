package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.SavedBin
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.test.assertFailsWith

class ExportImportTest {

    private val source = StoreHarness()

    private suspend fun learnedExport(): ByteArray {
        source.store.start(setOf(SIM_A))
        source.seedRereads(rereadsA)
        source.store.addCount(crashesA, T0 + HOUR)
        source.store.addExposure(crashesA, T0, T0 + 10 * HOUR)
        return source.store.export().data
    }

    /** Replaces the checksum, so that a test can change the body and still pass the checksum. */
    private fun withCrc(body: ByteArray): ByteArray {
        val crc = CRC32().apply { update(body) }
        return ByteBuffer.allocate(body.size + 4).put(body).putInt(crc.value.toInt()).array()
    }

    private fun body(data: ByteArray): ByteArray = data.copyOf(data.size - 4)

    /** The reject reason, or null when the data decoded. */
    private fun reasonOf(decoded: BaselineExportCodec.Decoded): ImportRejectReason? =
        (decoded as? BaselineExportCodec.Decoded.Rejected)?.reason

    @Test
    fun `an export holds the SIM hash and never a cluster key`() = runTest {
        source.store.start(setOf(SIM_A))
        source.store.addCount(rereadsA, T0 + 10 * HOUR)
        source.store.addCount(rereadsClusterA, T0 + 10 * HOUR)

        val export = source.store.export()

        assertThat(export.entries).isEqualTo(1)
        assertThat(export.skippedClusterKeys).isEqualTo(1)
        assertThat(export.truncatedBins).isEqualTo(0)
        assertThat(export.simsNotRestored).isEqualTo(0)
        val text = String(export.data, Charsets.ISO_8859_1)
        assertThat(text).contains(SIM_A)
        assertThat(text).contains("001-01")
        assertThat(text).doesNotContain("enb")
        assertThat(text).doesNotContain("lte:")
    }

    @Test
    fun `an export holds only the current SIMs`() = runTest {
        source.store.start(setOf(SIM_A))
        source.store.addCount(rereadsA, T0 + 10 * HOUR)
        source.store.addCount(rereadsB, T0 + 10 * HOUR)

        val export = source.store.export()

        assertThat(export.entries).isEqualTo(1)
        assertThat(String(export.data, Charsets.ISO_8859_1)).doesNotContain(SIM_B)
    }

    @Test
    fun `an export says when a current SIM was not read`() = runTest {
        source.store.start(setOf(SIM_A))
        source.store.addCount(rereadsA, T0 + 10 * HOUR)
        source.store.save()
        val next = source.restart()
        next.db.failLoads = 2
        next.store.start(setOf(SIM_A))

        assertThat(next.store.export().simsNotRestored).isEqualTo(1)
    }

    @Test
    fun `an export stops at the limit on whole keys and counts what it left out`() = runTest {
        val small = StoreHarness(storeConfig = BaselineStoreConfig(maxExportEntries = 1))
        small.store.start(setOf(SIM_A))
        small.store.addCount(rereadsA, T0 + 9 * HOUR)
        small.store.addCount(rereadsA, T0 + 10 * HOUR)
        small.store.addCount(crashesA, T0 + HOUR)

        val export = small.store.export()

        // The rereads key has two bins and does not fit, so none of its bins goes in.
        assertThat(export.entries).isEqualTo(1)
        assertThat(export.truncatedBins).isEqualTo(2)
        val decoded = BaselineExportCodec.decode(export.data, maxEntries = 10) as BaselineExportCodec.Decoded.Ok
        assertThat(decoded.bins.map { it.key }).containsExactly(crashesA)
    }

    @Test
    fun `an import never replaces the saved bins of a SIM that is not in the phone`() = runTest {
        val history = StoreHarness()
        history.store.start(setOf(SIM_A))
        history.store.addCount(rereadsA, T0 + 10 * HOUR, 9L)
        history.store.save()
        val saved = history.db.rowsOf(SIM_A).single { it.bin == 10 }
        val target = history.restart()
        target.store.start(setOf(SIM_B))

        val result = target.store.import(learnedExport()) as ImportResult.Imported

        assertThat(result.simsSkipped).isEqualTo(0)
        assertThat(result.restore.alreadyRestored).isEqualTo(1)
        assertThat(target.db.rowsOf(SIM_A).single { it.bin == 10 }.stats).isEqualTo(saved.stats)
        assertThat(target.db.rowsOf(SIM_A)).hasSize(169)
        assertThat(target.stats.keys()).isEmpty()
    }

    @Test
    fun `an import skips a SIM whose saved bins cannot be read`() = runTest {
        val data = learnedExport()
        val absent = StoreHarness()
        absent.store.start(setOf(SIM_B))
        absent.db.failLoads = 1

        val skippedAbsent = absent.store.import(data) as ImportResult.Imported

        assertThat(skippedAbsent.simsSkipped).isEqualTo(1)
        assertThat(skippedAbsent.restore.restored).isEqualTo(0)
        assertThat(absent.db.all).isEmpty()

        val unread = StoreHarness()
        unread.db.failLoads = 2
        unread.store.start(setOf(SIM_A))

        val skippedCurrent = unread.store.import(data) as ImportResult.Imported

        assertThat(skippedCurrent.simsSkipped).isEqualTo(1)
        assertThat(unread.stats.keys()).isEmpty()
        assertThat(unread.db.all).isEmpty()
    }

    @Test
    fun `an import restores the bins and saves them`() = runTest {
        val data = learnedExport()
        val target = StoreHarness()
        target.store.start(setOf(SIM_A))

        val result = target.store.import(data)

        assertThat(result).isEqualTo(
            ImportResult.Imported(
                RestoreTally(restored = 169, alreadyRestored = 0, rejected = 0, invalidRows = 0),
                SaveResult.Saved(rows = 169, pending = 0),
                simsSkipped = 0,
            ),
        )
        assertThat(target.stats.savedBins(rereadsA)).isEqualTo(source.stats.savedBins(rereadsA))
        assertThat(target.stats.savedBins(crashesA)).isEqualTo(source.stats.savedBins(crashesA))
        assertThat(target.db.rowsOf(SIM_A)).hasSize(169)
    }

    @Test
    fun `imported bins survive a restart`() = runTest {
        val data = learnedExport()
        val target = StoreHarness()
        target.store.start(setOf(SIM_A))
        target.store.import(data)

        val next = target.restart()
        next.store.start(setOf(SIM_A))

        assertThat(next.stats.savedBins(rereadsA)).isEqualTo(source.stats.savedBins(rereadsA))
    }

    @Test
    fun `an import of a SIM that is not in the phone saves it and keeps it out of memory`() = runTest {
        val data = learnedExport()
        val target = StoreHarness()
        target.store.start(setOf(SIM_B))

        val result = target.store.import(data)

        assertThat(result).isInstanceOf(ImportResult.Imported::class.java)
        assertThat(target.stats.keys()).isEmpty()
        assertThat(target.db.rowsOf(SIM_A)).hasSize(169)
    }

    @Test
    fun `an import into a store that restored the same bins changes nothing there`() = runTest {
        val data = learnedExport()
        source.store.save()
        val next = source.restart()
        next.store.start(setOf(SIM_A))

        val result = next.store.import(data) as ImportResult.Imported

        assertThat(result.restore.alreadyRestored).isEqualTo(169)
        assertThat(result.restore.restored).isEqualTo(0)
        assertThat(result.save).isEqualTo(SaveResult.NothingToSave(pending = 0))
    }

    @Test
    fun `an empty export imports nothing`() = runTest {
        val empty = source.store.export()
        assertThat(empty.entries).isEqualTo(0)
        val target = StoreHarness()

        val result = target.store.import(empty.data)

        assertThat(result).isEqualTo(
            ImportResult.Imported(RestoreTally(0, 0, 0, 0), SaveResult.NothingToSave(pending = 0), simsSkipped = 0),
        )
    }

    @Test
    fun `damaged data changes nothing`() = runTest {
        val data = learnedExport()
        data[data.size / 2] = (data[data.size / 2].toInt() xor 0x10).toByte()
        val target = StoreHarness()
        target.store.start(setOf(SIM_A))

        assertThat(target.store.import(data)).isEqualTo(ImportResult.Rejected(ImportRejectReason.BAD_CHECKSUM))
        assertThat(target.stats.keys()).isEmpty()
        assertThat(target.db.all).isEmpty()
    }

    @Test
    fun `cut data is refused`() = runTest {
        val data = learnedExport()
        val target = StoreHarness()

        assertThat(target.store.import(data.copyOf(data.size - 10))).isInstanceOf(ImportResult.Rejected::class.java)
        assertThat(target.store.import(ByteArray(0))).isEqualTo(ImportResult.Rejected(ImportRejectReason.BAD_HEADER))
        assertThat(target.store.import(data.copyOf(8))).isEqualTo(ImportResult.Rejected(ImportRejectReason.BAD_HEADER))
    }

    @Test
    fun `data with another header or version is refused`() = runTest {
        val data = learnedExport()
        val target = StoreHarness()

        val header = data.copyOf().also { it[0] = 'X'.code.toByte() }
        assertThat(target.store.import(header)).isEqualTo(ImportResult.Rejected(ImportRejectReason.BAD_HEADER))
        val version = data.copyOf().also { it[4] = 2 }
        assertThat(target.store.import(version))
            .isEqualTo(ImportResult.Rejected(ImportRejectReason.UNSUPPORTED_VERSION))
    }

    @Test
    fun `data with more entries than the limit is refused`() = runTest {
        val data = learnedExport()
        val target = StoreHarness(storeConfig = BaselineStoreConfig(maxExportEntries = 10))

        val result = target.store.import(data)

        assertThat(result).isInstanceOf(ImportResult.Rejected::class.java)
        assertThat((result as ImportResult.Rejected).reason)
            .isAnyOf(ImportRejectReason.TOO_LARGE, ImportRejectReason.TOO_MANY_ENTRIES)
    }

    @Test
    fun `an entry count above the limit is refused before any entry is read`() {
        val body = ByteBuffer.allocate(9).put(byteArrayOf(0x4E, 0x4A, 0x42, 0x58, 1)).putInt(Int.MAX_VALUE).array()

        val decoded = BaselineExportCodec.decode(withCrc(body), maxEntries = 10)

        assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.TOO_MANY_ENTRIES)
    }

    @Test
    fun `an entry count above the entries present is refused`() {
        val one = BaselineExportCodec.encode(listOf(sampleBin()))
        val body = body(one).also { ByteBuffer.wrap(it).putInt(5, 2) }

        val decoded = BaselineExportCodec.decode(withCrc(body), maxEntries = 10)

        assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.BAD_ENTRY)
    }

    @Test
    fun `two entries with the same key and bin are refused`() {
        val saved = sampleBin()

        val decoded = BaselineExportCodec.decode(BaselineExportCodec.encode(listOf(saved, saved)), maxEntries = 10)

        assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.DUPLICATE_ENTRY)
    }

    @Test
    fun `bytes after the last entry are refused`() {
        val one = BaselineExportCodec.encode(listOf(sampleBin()))

        val decoded = BaselineExportCodec.decode(withCrc(body(one) + byteArrayOf(0)), maxEntries = 10)

        assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.TRAILING_BYTES)
    }

    @Test
    fun `an entry with a bin that does not fit its metric is refused`() {
        val good = sampleBin()
        val weekly = SavedBin(crashesA, 10, good.data)
        val outside = SavedBin(rereadsA, 168, good.data)

        for (bad in listOf(weekly, outside)) {
            val decoded = BaselineExportCodec.decode(BaselineExportCodec.encode(listOf(bad)), maxEntries = 10)
            assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.BAD_ENTRY)
        }
    }

    @Test
    fun `an entry with encoded data that is not valid is refused`() {
        val good = sampleBin()
        val broken = good.data.also { it[0] = 0 }

        val decoded = BaselineExportCodec.decode(
            BaselineExportCodec.encode(listOf(SavedBin(rereadsA, good.bin, broken))),
            maxEntries = 10,
        )

        assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.BAD_ENTRY)
    }

    @Test
    fun `an entry with a field that is not valid is refused`() {
        val one = BaselineExportCodec.encode(listOf(sampleBin()))
        // The first hash character follows the header (9 bytes) and the hash length (1 byte).
        val space = body(one).also { it[10] = ' '.code.toByte() }
        val emptyHash = body(one).also { it[9] = 0 }

        for (bad in listOf(space, emptyHash)) {
            val decoded = BaselineExportCodec.decode(withCrc(bad), maxEntries = 10)
            assertThat(reasonOf(decoded)).isEqualTo(ImportRejectReason.BAD_ENTRY)
        }
    }

    @Test
    fun `the codec refuses to encode a cluster bin`() {
        val cluster = SavedBin(rereadsClusterA, 10, sampleBin().data)

        assertFailsWith<IllegalArgumentException> { BaselineExportCodec.encode(listOf(cluster)) }
    }

    private fun sampleBin(): SavedBin {
        val h = StoreHarness()
        h.stats.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 10 * MINUTE)
        return h.stats.savedBins(rereadsA).single()
    }
}
