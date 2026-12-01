package dev.nightjar.mast.recorder.devexport

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

class DevExportAssemblerTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** Recorder rows with seeded synthetic identifiers, and one SIM manager frame. */
    private class FakeTables : RecorderTables {
        var masks = true
        var failCopy = false
        val maskCalls = ArrayList<Boolean>()
        var copies = 0

        override suspend fun copyPlain(target: File, fromMs: Long, toMs: Long): Map<String, Long> {
            copies++
            if (failCopy) throw IOException("copy failed")
            target.writeText(ROWS)
            return mapOf("raw_events" to 3L, "raw_frames" to 2L)
        }

        override suspend fun redact(target: File, maskIdentifiers: Boolean): RedactionCounts {
            maskCalls += maskIdentifiers
            var text = target.readText().lines().filterNot { it.contains("mmgsdi") }.joinToString("\n")
            if (maskIdentifiers && masks) {
                text = text.replace(Regex("\\d{15,20}")) { "***" + it.value.takeLast(4) }
                    .replace(Regex("\\+\\d{7,15}")) { "***" + it.value.takeLast(4) }
            }
            target.writeText(text)
            return RedactionCounts(maskedValues = if (maskIdentifiers) 4 else 0, removedFrames = 1)
        }
    }

    private class FakeLock(var on: Boolean = false, var passes: Boolean = true) : DevExportLock {
        var asked = 0

        override suspend fun enabled(): Boolean = on

        override suspend fun authenticate(): Boolean {
            asked++
            return passes
        }
    }

    private val tables = FakeTables()
    private val lock = FakeLock()
    private val logged = ArrayList<DevExportLogEntry>()
    private val shared = ArrayList<File>()
    private var failLog = false
    private var failShare = false
    private var sliceList: List<DevSlice> = listOf(DevSlice("slice-1.qmdl", 1_000) { ByteArrayInputStream(byteArrayOf(1, 2, 0x7E)) })
    private val tempDir: File by lazy { temp.newFolder("no_backup") }
    private val exportDir: File by lazy { temp.newFolder("exports") }
    private var now = 1_795_420_800_000L

    private fun assembler() = DevExportAssembler(
        tables = tables,
        slices = { _, _ -> sliceList },
        info = { DevExportInfo(1, "1.0", "CPH2649", "MPSS.DE.7.0", "oneplus13-cph2649", 1, mapOf("network_downgrade" to 2, "auth_failure_burst" to 1)) },
        lock = lock,
        log = { entry ->
            if (failLog) throw IOException("log failed")
            logged.add(entry)
        },
        share = { file ->
            if (failShare) throw IllegalStateException("no activity")
            shared.add(file)
        },
        tempDir = tempDir,
        exportDir = exportDir,
        nowMs = { now },
    )

    private fun entries(zip: File): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                out[entry.name] = input.readBytes()
            }
        }
        return out
    }

    private val request = DevExportRequest(1_000, 2_000)

    // --- Masked export -------------------------------------------------------------------------------

    @Test
    fun `the zip holds the manifest, the recorder database and the slices, and goes to the share sheet`() = runTest {
        val result = assembler().export(request)

        assertThat(result).isInstanceOf(DevExportResult.Written::class.java)
        val written = result as DevExportResult.Written
        val files = entries(written.file)
        assertThat(files.keys).containsExactly("recorder.sqlite", "slices/slice-1.qmdl", "manifest.json").inOrder()
        val manifest = files.getValue("manifest.json").toString(Charsets.UTF_8)
        assertThat(manifest).contains("\"format\":\"nightjar-devexport/1\"")
        assertThat(manifest).contains("\"redaction\":\"masked\"")
        assertThat(manifest).contains("\"deviceModel\":\"CPH2649\"")
        assertThat(manifest).contains("\"profile\":{\"id\":\"oneplus13-cph2649\",\"version\":1}")
        assertThat(manifest).contains("{\"id\":\"auth_failure_burst\",\"version\":1},{\"id\":\"network_downgrade\",\"version\":2}")
        assertThat(manifest).contains("\"range\":{\"fromMs\":1000,\"toMs\":2000}")
        assertThat(manifest).contains("\"path\":\"recorder.sqlite\"")
        assertThat(shared).containsExactly(written.file)
        assertThat(written.shared).isTrue()
        assertThat(written.slices).isEqualTo(1)
    }

    @Test
    fun `a seeded identifier never reaches the zip`() = runTest {
        val written = assembler().export(request) as DevExportResult.Written

        for ((name, bytes) in entries(written.file)) {
            assertWithMessage(name).that(IdentifierScan.count(ByteArrayInputStream(bytes))).isEqualTo(0L)
            val text = bytes.toString(Charsets.ISO_8859_1)
            assertThat(text).doesNotContain(IMSI)
            assertThat(text).doesNotContain(IMEI)
            assertThat(text).doesNotContain(ICCID)
            assertThat(text).doesNotContain(MSISDN)
            assertThat(text).doesNotContain("mmgsdi")
        }
        assertThat(tables.maskCalls).containsExactly(true)
    }

    @Test
    fun `the export is recorded as a developer export, and no plaintext copy is left`() = runTest {
        val written = assembler().export(request) as DevExportResult.Written

        val entry = logged.single()
        assertThat(entry.kind).isEqualTo(DevExportLog.KIND_DEVELOPER)
        assertThat(entry.redacted).isTrue()
        assertThat(entry.sha256).isEqualTo(written.sha256)
        assertThat(entry.bytes).isEqualTo(written.file.length())
        assertThat(tempDir.list()).isEmpty()
        assertThat(exportDir.list()!!.toList()).containsExactly(written.file.name)
    }

    @Test
    fun `a redaction that leaves an identifier stops the export`() = runTest {
        tables.masks = false

        val result = assembler().export(request)

        assertThat(result).isInstanceOf(DevExportResult.Failed::class.java)
        assertThat(exportDir.list()).isEmpty()
        assertThat(tempDir.list()).isEmpty()
        assertThat(logged).isEmpty()
        assertThat(shared).isEmpty()
    }

    // --- Unmasked export -----------------------------------------------------------------------------

    @Test
    fun `an unmasked export needs an explicit confirmation`() = runTest {
        val result = assembler().export(request.copy(unmasked = true))

        assertThat(result).isEqualTo(DevExportResult.Refused(RefuseReason.CONFIRMATION_NEEDED))
        assertThat(tables.copies).isEqualTo(0)
    }

    @Test
    fun `an unmasked export asks for the app lock when it is on`() = runTest {
        lock.on = true
        lock.passes = false

        val result = assembler().export(request.copy(unmasked = true, unmaskedConfirmed = true))

        assertThat(result).isEqualTo(DevExportResult.Refused(RefuseReason.LOCK_NOT_PASSED))
        assertThat(lock.asked).isEqualTo(1)
        assertThat(tables.copies).isEqualTo(0)
    }

    @Test
    fun `an unmasked export keeps identifiers but still removes the SIM manager frames`() = runTest {
        lock.on = true

        val written = assembler().export(request.copy(unmasked = true, unmaskedConfirmed = true)) as DevExportResult.Written

        val db = entries(written.file).getValue("recorder.sqlite").toString(Charsets.UTF_8)
        assertThat(db).contains(IMSI)
        assertThat(db).doesNotContain("mmgsdi")
        assertThat(tables.maskCalls).containsExactly(false)
        assertThat(logged.single().redacted).isFalse()
        assertThat(entries(written.file).getValue("manifest.json").toString(Charsets.UTF_8)).contains("\"redaction\":\"unmasked\"")
    }

    @Test
    fun `a masked export never asks for the app lock`() = runTest {
        lock.on = true

        assembler().export(request)

        assertThat(lock.asked).isEqualTo(0)
    }

    // --- Failures ------------------------------------------------------------------------------------

    @Test
    fun `a copy failure leaves no file`() = runTest {
        tables.failCopy = true

        val result = assembler().export(request)

        assertThat(result).isInstanceOf(DevExportResult.Failed::class.java)
        assertThat(tempDir.list()).isEmpty()
        assertThat(exportDir.list()).isEmpty()
    }

    @Test
    fun `a slice that cannot be read leaves no partial zip`() = runTest {
        sliceList = listOf(DevSlice("slice-1.qmdl", 1_000) { throw IOException("decrypt failed") })

        val result = assembler().export(request)

        assertThat(result).isInstanceOf(DevExportResult.Failed::class.java)
        assertThat(exportDir.list()).isEmpty()
        assertThat(tempDir.list()).isEmpty()
    }

    @Test
    fun `a log failure deletes the zip and shares nothing`() = runTest {
        failLog = true

        val result = assembler().export(request)

        assertThat(result).isInstanceOf(DevExportResult.Failed::class.java)
        assertThat(exportDir.list()).isEmpty()
        assertThat(shared).isEmpty()
    }

    @Test
    fun `a share sheet that cannot open keeps the recorded zip`() = runTest {
        failShare = true

        val written = assembler().export(request) as DevExportResult.Written

        assertThat(written.shared).isFalse()
        assertThat(written.file.isFile).isTrue()
        assertThat(logged).hasSize(1)
    }

    @Test
    fun `copies and partial zips that a killed process left are deleted`() = runTest {
        File(tempDir, "devexport-1.sqlite").writeText("old $IMSI")
        File(tempDir, "devexport-1.sqlite-journal").writeText("old")
        File(exportDir, "nightjar-devexport-20260101-000000.zip.part").writeText("old")
        File(tempDir, "keep.txt").writeText("not ours")

        assembler().export(request)

        assertThat(tempDir.list()!!.toList()).containsExactly("keep.txt")
        assertThat(exportDir.list()!!.none { it.endsWith(".part") }).isTrue()
    }

    @Test
    fun `slices with a name that is not plain, or that came before, are left out and counted`() = runTest {
        sliceList = listOf(
            DevSlice("slice-1.qmdl", 1_000) { ByteArrayInputStream(byteArrayOf(1)) },
            DevSlice("slice-1.qmdl", 1_500) { ByteArrayInputStream(byteArrayOf(2)) },
            DevSlice("../escape.qmdl", 1_600) { ByteArrayInputStream(byteArrayOf(3)) },
            DevSlice("notes.txt", 1_700) { ByteArrayInputStream(byteArrayOf(4)) },
        )

        val written = assembler().export(request) as DevExportResult.Written

        assertThat(written.slices).isEqualTo(1)
        assertThat(written.slicesLeftOut).isEqualTo(3)
        assertThat(entries(written.file).keys.filter { it.startsWith("slices/") }).containsExactly("slices/slice-1.qmdl")
    }

    @Test
    fun `two exports in one second get two files`() = runTest {
        val a = assembler()

        val first = a.export(request) as DevExportResult.Written
        val second = a.export(request) as DevExportResult.Written

        assertThat(first.file.name).isNotEqualTo(second.file.name)
        assertThat(exportDir.list()).hasLength(2)
    }

    // --- Helpers ---------------------------------------------------------------------------------------

    @Test
    fun `the scan finds IMSI, IMEI and ICCID runs only`() {
        fun count(text: String) = IdentifierScan.count(ByteArrayInputStream(text.toByteArray()))

        assertThat(count("a $IMSI b")).isEqualTo(1L)
        assertThat(count("$IMEI,$ICCID")).isEqualTo(2L)
        assertThat(count("ts=1795420800000 code=12345678901234567890123")).isEqualTo(0L)
        assertThat(count("1234567890123456789")).isEqualTo(0L)
        assertThat(count("***0001")).isEqualTo(0L)
        assertThat(count(IMSI)).isEqualTo(1L)
    }

    @Test
    fun `manifest text is escaped as JSON`() {
        assertThat(DevExportManifest.text("a\"b\\c\nd\u0001")).isEqualTo("\"a\\\"b\\\\c\\nd\\u0001\"")
    }

    @Test
    fun `the default range is the last seven days`() {
        val r = DevExportRequest.lastWeek(now)

        assertThat(r.toMs - r.fromMs).isEqualTo(DevExportRequest.DEFAULT_RANGE_MS)
        assertThat(DevExportRequest.lastWeek(5).fromMs).isEqualTo(0L)
    }

    private companion object {
        const val IMSI = "001010000000001"
        const val IMEI = "490154203237518"
        const val ICCID = "8901260000000000001"
        const val MSISDN = "+15550100"
        const val ROWS = "raw_events imsi=$IMSI imei=$IMEI\nraw_events iccid=$ICCID msisdn=$MSISDN\n" +
            "raw_frames mmgsdi read ok\nraw_frames rrc ok"
    }
}
