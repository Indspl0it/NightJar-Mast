package dev.nightjar.mast.store.export.bundle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.WipeLogRow
import dev.nightjar.mast.store.api.fake.FakeExportLogDao
import dev.nightjar.mast.store.export.bundle.BundleFixtures.DEVICE
import dev.nightjar.mast.store.export.bundle.BundleFixtures.OWN_IMSI
import dev.nightjar.mast.store.export.bundle.BundleFixtures.finding
import dev.nightjar.mast.store.export.bundle.BundleFixtures.incident
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.redact.OwnIdentifiers
import dev.nightjar.mast.store.export.redact.OwnImsi
import dev.nightjar.mast.store.export.redact.RedactionProfile
import dev.nightjar.mast.store.lock.SensitiveOperation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class ExportBundleAssemblerTest {
    @get:Rule
    val temp = TemporaryFolder()

    // The real time, because the files get real modification times and the cleanup compares them.
    private val now = System.currentTimeMillis()

    private class Context(var own: () -> OwnIdentifiers) : ExportContextSource {
        override suspend fun deviceInfo(): ExportDeviceInfo = DEVICE

        override suspend fun ownIdentifiers(): OwnIdentifiers = own()
    }

    private class FailingLog : ExportLogDao {
        override suspend fun insertExport(row: ExportRow): Long = throw IllegalStateException("disk full")

        override fun observeExports(): Flow<List<ExportRow>> = flowOf(emptyList())

        override suspend fun updateExportFile(id: Long, fileSha256: String, sizeBytes: Long): Int = 0

        override suspend fun insertWipe(row: WipeLogRow): Long = 0

        override suspend fun wipes(): List<WipeLogRow> = emptyList()
    }

    private class Rig(
        val assembler: ExportBundleAssembler,
        val files: ExportFiles,
        val log: ExportLogDao,
        val auths: MutableList<SensitiveOperation>,
    )

    private fun TestScope.rig(
        auth: Boolean = true,
        signer: ExportSigner = SoftwareSigner(),
        log: ExportLogDao = FakeExportLogDao(),
        own: () -> OwnIdentifiers = { OwnIdentifiers(imsis = listOf(OwnImsi(OWN_IMSI, 2))) },
    ): Rig {
        val files = ExportFiles(File(temp.root, "exports"))
        val auths = ArrayList<SensitiveOperation>()
        val writer = EvidenceBundleWriter({ "<html></html>" }, { _, out -> out.write(1) }, { ByteArray(0) }, signer)
        val assembler = ExportBundleAssembler(
            records = { _, _ -> flowOf(incident(1, now - 1_000, detail = "with $OWN_IMSI"), finding(2, 1, now - 900)) },
            context = Context(own),
            freshAuth = { operation ->
                auths += operation
                auth
            },
            writer = writer,
            files = files,
            exportLog = log,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            random = SecureRandom(),
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        return Rig(assembler, files, log, auths)
    }

    private val selection = ExportSelection.Incidents(setOf(1L))

    private fun exportFiles(files: ExportFiles): List<String> = files.dir.listFiles()?.map { it.name }?.sorted() ?: emptyList()

    @Test
    fun `a default export is ready, recorded and redacted`() = runTest {
        val rig = rig()
        val outcome = rig.assembler.assemble(ExportRequest(selection))

        assertThat(outcome).isInstanceOf(ExportOutcome.Ready::class.java)
        val ready = outcome as ExportOutcome.Ready
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").format(Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC))
        assertThat(ready.file.name).isEqualTo("nightjar-evidence-$stamp.zip")
        assertThat(ready.redaction).isEqualTo(RedactionProfile.DEFAULT)
        assertThat(exportFiles(rig.files)).containsExactly(ready.file.name)
        assertThat(rig.auths).isEmpty()

        val bytes = ready.file.readBytes()
        assertThat(ready.sha256).isEqualTo(ChainHash.toHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        assertThat(ready.sizeBytes).isEqualTo(bytes.size.toLong())
        val entries = unzip(bytes)
        assertThat(entries.getValue("records.jsonl").toString(Charsets.UTF_8)).doesNotContain(OWN_IMSI)
        assertThat(manifestOf(entries).fields["redaction"]).isEqualTo(JsonString("default"))
        assertThat(signatureValid(manifestOf(entries))).isTrue()

        val row = rig.log.observeExports().first().single()
        assertThat(row.id).isEqualTo(ready.exportId)
        assertThat(row.kind).isEqualTo("evidence")
        assertThat(row.redaction).isEqualTo("default")
        assertThat(row.incidentIds).isEqualTo("[1]")
        assertThat(row.fileSha256).isEqualTo(ready.sha256)
        assertThat(row.chainHead).isEqualTo(ready.chainHead)
        assertThat(row.includesRaw).isFalse()
    }

    @Test
    fun `including identifiers needs a fresh authentication, and a failed one writes nothing`() = runTest {
        val rig = rig(auth = false)
        val outcome = rig.assembler.assemble(ExportRequest(selection, includeIdentifiers = true))

        assertThat(outcome).isEqualTo(ExportOutcome.AuthenticationRequired)
        assertThat(rig.auths).containsExactly(SensitiveOperation.UNREDACTED_EXPORT)
        assertThat(exportFiles(rig.files)).isEmpty()
        assertThat(rig.log.observeExports().first()).isEmpty()
    }

    @Test
    fun `with a passed authentication the export is unredacted and says so`() = runTest {
        val rig = rig(auth = true)
        val ready = rig.assembler.assemble(ExportRequest(selection, includeIdentifiers = true)) as ExportOutcome.Ready
        val entries = unzip(ready.file.readBytes())

        assertThat(ready.redaction).isEqualTo(RedactionProfile.UNREDACTED)
        assertThat(manifestOf(entries).fields["redaction"]).isEqualTo(JsonString("unredacted"))
        assertThat(rig.log.observeExports().first().single().redaction).isEqualTo("unredacted")
    }

    @Test
    fun `a signing failure leaves no file and no row`() = runTest {
        val rig = rig(signer = SoftwareSigner(failing = true))
        assertThat(rig.assembler.assemble(ExportRequest(selection))).isEqualTo(ExportOutcome.Failed(FailReason.SIGNING))
        assertThat(exportFiles(rig.files)).isEmpty()
        assertThat(rig.log.observeExports().first()).isEmpty()
    }

    @Test
    fun `an export that cannot be recorded is deleted`() = runTest {
        val rig = rig(log = FailingLog())
        assertThat(rig.assembler.assemble(ExportRequest(selection))).isEqualTo(ExportOutcome.Failed(FailReason.STORAGE))
        assertThat(exportFiles(rig.files)).isEmpty()
    }

    @Test
    fun `an invalid raw file path fails the request and leaves nothing`() = runTest {
        val rig = rig()
        val request = ExportRequest(selection, rawFiles = listOf(RawFileSource("../x", 1) { error("not read") }))
        assertThat(rig.assembler.assemble(request)).isEqualTo(ExportOutcome.Failed(FailReason.INVALID_REQUEST))
        assertThat(exportFiles(rig.files)).isEmpty()
    }

    @Test
    fun `unreadable own identifiers still export, and the manifest says they were unknown`() = runTest {
        val rig = rig(own = { throw IllegalStateException("SIM not readable") })
        val ready = rig.assembler.assemble(ExportRequest(selection)) as ExportOutcome.Ready
        val manifest: JsonObject = manifestOf(unzip(ready.file.readBytes()))
        assertThat(manifest.fields["own_identifiers_unknown"]).isEqualTo(JsonBool(true))
    }

    @Test
    fun `two exports in the same minute get two files`() = runTest {
        val rig = rig()
        val first = rig.assembler.assemble(ExportRequest(selection)) as ExportOutcome.Ready
        val second = rig.assembler.assemble(ExportRequest(selection)) as ExportOutcome.Ready
        assertThat(second.file).isNotEqualTo(first.file)
        assertThat(exportFiles(rig.files)).hasSize(2)
    }

    @Test
    fun `an export deletes the expired exports first`() = runTest {
        val rig = rig()
        rig.files.dir.mkdirs()
        val old = File(rig.files.dir, "old.zip").apply {
            writeText("old")
            setLastModified(now - ExportFiles.MAX_AGE_MS - 1)
        }
        rig.assembler.assemble(ExportRequest(selection))
        assertThat(old.exists()).isFalse()
    }

    @Test
    fun `a range export records the range and the incidents it held`() = runTest {
        val rig = rig()
        val ready = rig.assembler.assemble(ExportRequest(ExportSelection.Range(now - 10_000, now))) as ExportOutcome.Ready
        val row = rig.log.observeExports().first().single()
        assertThat(row.fromMs).isEqualTo(now - 10_000)
        assertThat(row.toMs).isEqualTo(now)
        assertThat(row.incidentIds).isEqualTo("[1]")
        val range = manifestOf(unzip(ready.file.readBytes())).fields["range"] as JsonObject
        assertThat(range.fields.keys).containsExactly("from_ms", "to_ms")
    }
}
