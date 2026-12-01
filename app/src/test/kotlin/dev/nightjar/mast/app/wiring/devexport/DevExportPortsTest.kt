package dev.nightjar.mast.app.wiring.devexport

import dev.nightjar.mast.recorder.devexport.DevExportLog
import dev.nightjar.mast.recorder.devexport.DevExportLogEntry
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.export.bundle.RawFileSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevExportPortsTest {

    @Test
    fun slicesGetTheirPlainFileNameAndOpenTheFilteredContent() = runTest {
        val asked = mutableListOf<Pair<Long, Long>>()
        val source = QmdlDevSliceSource { fromMs, toMs ->
            asked += fromMs to toMs
            listOf(RawFileSource("raw/slice-12.qmdl", 1_000, identifiersRemoved = true) { ByteArrayInputStream(byteArrayOf(4, 5)) })
        }

        val slices = source.slices(1_000, 2_000)

        assertEquals(listOf(1_000L to 2_000L), asked)
        assertEquals("slice-12.qmdl", slices.single().name)
        assertEquals(1_000L, slices.single().fromMs)
        assertContentEquals(byteArrayOf(4, 5), slices.single().open().use { it.readBytes() })
        assertTrue(QmdlDevSliceSource { _, _ -> emptyList() }.slices(0, 1).isEmpty())
    }

    @Test
    fun aModemBuildThatCannotBeReadIsNull() = runTest {
        fun info(build: suspend () -> String?) = AppDevExportInfo(1, { "1.0" }, { "Model" }, build)

        assertEquals("MPSS.1", info { "MPSS.1" }.info().modemBuild)
        assertNull(info { null }.info().modemBuild)
        assertNull(info { " " }.info().modemBuild)
        assertNull(info { throw IllegalStateException("no modem") }.info().modemBuild)
        assertFailsWith<CancellationException> { info { throw CancellationException("stop") }.info() }
        val about = info { null }.info()
        assertEquals(1, about.schemaVersion)
        assertNull(about.profileId)
        assertTrue(about.analyzers.isEmpty())
    }

    @Test
    fun aFailedAuthenticationNeverPasses() = runTest {
        assertTrue(AppDevExportLock({ true }, { true }).authenticate())
        assertFalse(AppDevExportLock({ true }, { false }).authenticate())
        assertFalse(AppDevExportLock({ true }, { throw IllegalStateException("no activity") }).authenticate())
        assertTrue(AppDevExportLock({ true }, { true }).enabled())
        assertFalse(AppDevExportLock({ false }, { true }).enabled())
    }

    @Test
    fun eachExportIsAnExportsRowWithItsRedaction() = runTest {
        val rows = mutableListOf<ExportRow>()
        val log = StoreDevExportLog { rows += it; rows.size.toLong() }
        val entry = DevExportLogEntry(DevExportLog.KIND_DEVELOPER, 5_000, 1_000, 2_000, "nightjar-devexport-x.zip", 42, "ab", redacted = true)

        log.record(entry)
        log.record(entry.copy(redacted = false))

        assertEquals(
            ExportRow(
                tsMs = 5_000,
                kind = "developer",
                fromMs = 1_000,
                toMs = 2_000,
                redaction = "default",
                includesRaw = true,
                fileSha256 = "ab",
                sizeBytes = 42,
            ),
            rows[0],
        )
        assertEquals("unredacted", rows[1].redaction)
    }
}
