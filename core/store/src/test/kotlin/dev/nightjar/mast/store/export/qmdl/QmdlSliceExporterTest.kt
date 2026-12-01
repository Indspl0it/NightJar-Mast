package dev.nightjar.mast.store.export.qmdl

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import dev.nightjar.mast.store.api.fake.FakeEncryptedFiles
import dev.nightjar.mast.store.api.fake.FakeRawDao
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class QmdlSliceExporterTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val raw = FakeRawDao()
    private val files = FakeEncryptedFiles()
    private val folder: File by lazy { temp.newFolder("slices") }

    private val normal = byteArrayOf(0x10, 0, 15, 0, 15, 0, 0xC0.toByte(), 0xB0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3)
    private val uim = byteArrayOf(0x10, 0, 15, 0, 15, 0, 0x98.toByte(), 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 9, 9, 9)
    private val plaintext = QmdlHdlc.frame(normal) + QmdlHdlc.frame(uim)

    private suspend fun slice(
        fileName: String,
        fromMs: Long,
        state: String = RawSliceState.COMPLETE,
        kind: String = QmdlSliceExporter.KIND_QMDL,
        write: Boolean = true,
    ): RawSliceRow {
        if (write) files.sink(File(folder, fileName)).use { it.write(plaintext) }
        val row = RawSliceRow(
            kind = kind,
            fromMs = fromMs,
            toMs = fromMs + 60_000,
            fileName = fileName,
            sizeBytes = plaintext.size.toLong(),
            sha256 = "",
            reason = "on_demand",
            state = state,
            createdMs = fromMs,
        )
        return row.copy(id = raw.insertSlice(row))
    }

    private fun exporter(dao: RawDao = raw, max: Int = QmdlSliceExporter.DEFAULT_MAX_SLICES) =
        QmdlSliceExporter(dao, files, folder, maxSlices = max)

    @Test
    fun `complete QMDL slices of the window become filtered raw files`() = runTest {
        val first = slice("a.qmdl", 1_000)
        slice("b.qmdl", 2_000, state = RawSliceState.WRITING)
        slice("c.qmdl", 3_000, state = RawSliceState.FAILED, write = false)
        slice("d.pcap", 4_000, kind = "pcap")

        val selection = exporter().select(0, 100_000, emptySet(), QmdlFilterMode.IDENTIFIERS_REMOVED)

        assertThat(selection.files.map { it.path }).containsExactly("raw/slice-${first.id}.qmdl")
        assertThat(selection.notComplete).isEqualTo(2)
        assertThat(selection.leftOut).isEqualTo(0)
        val out = selection.files.single().openStream().use { it.readBytes() }
        assertThat(out.toList()).isEqualTo(QmdlHdlc.frame(normal).toList())
        assertThat(selection.files.single().ts).isEqualTo(1_000L)
        assertThat(selection.files.single().identifiersRemoved).isTrue()
    }

    @Test
    fun `an export without redaction gets the slice as it was recorded`() = runTest {
        slice("a.qmdl", 1_000)

        val file = exporter().select(0, 100_000, emptySet(), QmdlFilterMode.AS_RECORDED).files.single()

        assertThat(file.openStream().use { it.readBytes() }.toList()).isEqualTo(plaintext.toList())
        assertThat(file.identifiersRemoved).isFalse()
    }

    @Test
    fun `the filter counters come with the stream`() = runTest {
        val row = slice("a.qmdl", 1_000)
        val stats = QmdlFilterStats()

        exporter().open(row, QmdlFilterMode.IDENTIFIERS_REMOVED, stats).use { it.readBytes() }

        assertThat(stats.kept.get()).isEqualTo(1L)
        assertThat(stats.removed.get()).isEqualTo(1L)
    }

    @Test
    fun `two reads give the same bytes, so the bundle hash stays valid`() = runTest {
        slice("a.qmdl", 1_000)
        val file = exporter().select(0, 100_000, emptySet(), QmdlFilterMode.IDENTIFIERS_REMOVED).files.single()

        val first = file.openStream().use { it.readBytes() }
        val second = file.openStream().use { it.readBytes() }

        assertThat(second.toList()).isEqualTo(first.toList())
    }

    @Test
    fun `the slices of chosen incidents are used when incidents are chosen`() = runTest {
        val incidentSlice = slice("i.qmdl", 5_000)
        slice("other.qmdl", 6_000)
        val dao = object : RawDao by raw {
            override suspend fun slicesForIncident(incidentId: Long): List<RawSliceRow> =
                if (incidentId == 42L) listOf(incidentSlice, incidentSlice) else emptyList()
        }

        val selection = exporter(dao).select(0, 100_000, setOf(42L, 43L), QmdlFilterMode.IDENTIFIERS_REMOVED)

        assertThat(selection.files.map { it.path }).containsExactly("raw/slice-${incidentSlice.id}.qmdl")
    }

    @Test
    fun `slices above the limit are left out and counted`() = runTest {
        slice("a.qmdl", 1_000)
        slice("b.qmdl", 2_000)
        slice("c.qmdl", 3_000)

        val selection = exporter(max = 2).select(0, 100_000, emptySet(), QmdlFilterMode.IDENTIFIERS_REMOVED)

        assertThat(selection.files).hasSize(2)
        assertThat(selection.leftOut).isEqualTo(1)
    }

    @Test(expected = IOException::class)
    fun `a slice file name that is not a plain name is refused`() = runTest {
        val row = slice("a.qmdl", 1_000)
        exporter().open(row.copy(fileName = "../db.sqlite"), QmdlFilterMode.AS_RECORDED)
    }

    @Test(expected = IOException::class)
    fun `a missing slice file is an I O error`() = runTest {
        val row = slice("gone.qmdl", 1_000, write = false)
        exporter().open(row, QmdlFilterMode.IDENTIFIERS_REMOVED)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a window that ends before it starts is refused`() = runTest {
        exporter().select(10, 5, emptySet(), QmdlFilterMode.IDENTIFIERS_REMOVED)
    }
}
