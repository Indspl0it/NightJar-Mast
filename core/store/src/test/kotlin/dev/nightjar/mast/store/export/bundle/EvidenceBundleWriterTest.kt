package dev.nightjar.mast.store.export.bundle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.export.bundle.BundleFixtures.DEVICE
import dev.nightjar.mast.store.export.bundle.BundleFixtures.OWN_IMSI
import dev.nightjar.mast.store.export.bundle.BundleFixtures.finding
import dev.nightjar.mast.store.export.bundle.BundleFixtures.incident
import dev.nightjar.mast.store.export.bundle.BundleFixtures.obj
import dev.nightjar.mast.store.export.chain.BrokenReason
import dev.nightjar.mast.store.export.chain.ChainVerification
import dev.nightjar.mast.store.export.chain.ChainVerifier
import dev.nightjar.mast.store.export.chain.EXPORT_FORMAT
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.redact.OwnIdentifiers
import dev.nightjar.mast.store.export.redact.OwnImsi
import dev.nightjar.mast.store.export.redact.RedactionEngine
import dev.nightjar.mast.store.export.redact.RedactionProfile
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class EvidenceBundleWriterTest {
    private val signer = SoftwareSigner()
    private val writer = EvidenceBundleWriter(
        summaryHtml = { model -> "<html>${model.hashCode()}</html>" },
        summaryPdf = { _, out: OutputStream -> out.write("%PDF-1.4 test".toByteArray()) },
        verifyScript = { "print('verify')\n".toByteArray() },
        signer = signer,
    )
    private val nonce = "a".repeat(64)

    private val records = listOf(
        incident(1, 1_000, detail = "seen with $OWN_IMSI"),
        finding(10, 1, 1_100),
        finding(11, 1, 1_200, analyzer = "cloned_cell", version = 1),
    )

    private fun input(
        profile: RedactionProfile = RedactionProfile.DEFAULT,
        list: List<CollectedRecord> = records,
        raw: List<RawFileSource> = emptyList(),
        own: OwnIdentifiers = OwnIdentifiers(imsis = listOf(OwnImsi(OWN_IMSI, 2))),
        location: Boolean = true,
    ) = BundleInput(
        records = flowOf(*list.toTypedArray()),
        engine = RedactionEngine(profile, own, location),
        nonce = nonce,
        createdMs = 1_700_000_000_000,
        device = DEVICE,
        fromMs = null,
        toMs = null,
        rawFiles = raw,
    )

    private suspend fun bundle(input: BundleInput): Pair<BundleWriteResult, Map<String, ByteArray>> {
        val out = ByteArrayOutputStream()
        val result = writer.write(out, input)
        return result to unzip(out.toByteArray())
    }

    private fun raw(path: String, bytes: ByteArray) = RawFileSource(path, 1_500) { ByteArrayInputStream(bytes) }

    @Test
    fun `the bundle holds the records, the summaries, the script and the manifest, and no raw folder`() = runTest {
        val (_, entries) = bundle(input())
        assertThat(entries.keys).containsExactly(
            "records.jsonl", "summary.html", "summary.pdf", "verify/verify_chain.py", "manifest.json",
        ).inOrder()
        assertThat(entries.getValue("verify/verify_chain.py").toString(Charsets.UTF_8)).isEqualTo("print('verify')\n")
    }

    @Test
    fun `the chain verifies and the manifest names its head and count`() = runTest {
        val (result, entries) = bundle(input())
        val manifest = manifestOf(entries)
        val lines = recordLines(entries)

        assertThat(lines).hasSize(3)
        assertThat(result.recordCount).isEqualTo(3)
        assertThat(manifest.fields["record_count"]).isEqualTo(JsonInt(3))
        assertThat(manifest.fields["chain_head"]).isEqualTo(JsonString(result.chainHead))
        assertThat(ChainVerifier.verify(lines, nonce, result.chainHead, 3, ZipRawFiles(entries)))
            .isEqualTo(ChainVerification.Ok(3, result.chainHead))
    }

    @Test
    fun `the manifest holds every required fact and a valid signature`() = runTest {
        val (_, entries) = bundle(input())
        val manifest = manifestOf(entries)
        val fields = manifest.fields

        assertThat(fields["format"]).isEqualTo(JsonString(EXPORT_FORMAT))
        assertThat(fields["nonce"]).isEqualTo(JsonString(nonce))
        assertThat(fields["created_ms"]).isEqualTo(JsonInt(1_700_000_000_000))
        assertThat(fields["app_version"]).isEqualTo(JsonString(DEVICE.appVersion))
        assertThat(fields["device_model"]).isEqualTo(JsonString("TestPhone"))
        assertThat(fields["build_fingerprint"]).isEqualTo(JsonString(DEVICE.buildFingerprint!!))
        assertThat(fields["modem_build"]).isEqualTo(JsonNull)
        assertThat(fields["tier"]).isEqualTo(JsonString("T5"))
        assertThat(fields["profile_id"]).isEqualTo(JsonString("test-phone"))
        assertThat(fields["profile_version"]).isEqualTo(JsonInt(3))
        assertThat(fields["range"]).isEqualTo(JsonNull)
        assertThat(fields["incident_ids"]).isEqualTo(JsonArray(listOf(JsonInt(1))))
        assertThat(fields["redaction"]).isEqualTo(JsonString("default"))
        assertThat(fields["includes_raw"]).isEqualTo(JsonBool(false))
        assertThat(fields["analyzers"]).isEqualTo(
            JsonArray(
                listOf(
                    obj("id" to JsonString("cloned_cell"), "version" to JsonInt(1)),
                    obj("id" to JsonString("network_downgrade"), "version" to JsonInt(2)),
                ),
            ),
        )
        assertThat(fields["public_key"]).isEqualTo(JsonString(BundleManifest.base64(signer.keyPair.public.encoded)))
        assertThat(signatureValid(manifest)).isTrue()
    }

    @Test
    fun `a changed manifest field breaks the signature`() = runTest {
        val (_, entries) = bundle(input())
        val manifest = manifestOf(entries)
        val changed = JsonObject(manifest.fields + ("record_count" to JsonInt(2)))
        assertThat(signatureValid(changed)).isFalse()
    }

    @Test
    fun `the default redaction removes the own identifier from the records and the summary input`() = runTest {
        var summaryText = ""
        val capturing = EvidenceBundleWriter(
            summaryHtml = { model -> model.toString().also { summaryText = it } },
            summaryPdf = { _, _ -> },
            verifyScript = { ByteArray(0) },
            signer = signer,
        )
        val out = ByteArrayOutputStream()
        val result = capturing.write(out, input())
        val entries = unzip(out.toByteArray())

        assertThat(result.maskedValues).isAtLeast(1)
        for ((name, bytes) in entries) {
            assertThat(bytes.toString(Charsets.UTF_8)).doesNotContain(OWN_IMSI)
            assertThat(name).doesNotContain(OWN_IMSI)
        }
        assertThat(summaryText).doesNotContain(OWN_IMSI)
    }

    @Test
    fun `identifiers stay with the unredacted profile, and the manifest says so`() = runTest {
        val (_, entries) = bundle(input(profile = RedactionProfile.UNREDACTED))
        assertThat(entries.getValue("records.jsonl").toString(Charsets.UTF_8)).contains(OWN_IMSI)
        assertThat(manifestOf(entries).fields["redaction"]).isEqualTo(JsonString("unredacted"))
    }

    @Test
    fun `a record with SIM manager data is dropped and counted`() = runTest {
        val sim = CollectedRecord(RecordType.INCIDENT, 900, obj("id" to JsonInt(5), "kind" to JsonString("mmgsdi_trace")))
        val (result, entries) = bundle(input(profile = RedactionProfile.UNREDACTED, list = listOf(sim) + records))
        assertThat(result.recordsDropped).isEqualTo(1)
        assertThat(manifestOf(entries).fields["records_dropped"]).isEqualTo(JsonInt(1))
        assertThat(recordLines(entries)).hasSize(3)
    }

    @Test
    fun `the default profile leaves raw files out`() = runTest {
        val (result, entries) = bundle(input(raw = listOf(raw("raw/capture.qmdl", byteArrayOf(1, 2, 3)))))
        assertThat(entries.keys.none { it.startsWith("raw/") }).isTrue()
        assertThat(result.rawFiles).isEqualTo(0)
        assertThat(manifestOf(entries).fields["includes_raw"]).isEqualTo(JsonBool(false))
    }

    @Test
    fun `the default profile keeps a filtered QMDL capture and leaves an unfiltered file out`() = runTest {
        val filtered = byteArrayOf(5, 4, 3)
        val (result, entries) = bundle(
            input(
                raw = listOf(
                    RawFileSource("raw/slice-1.qmdl", 1_500, identifiersRemoved = true) { ByteArrayInputStream(filtered) },
                    raw("raw/capture.pcap", byteArrayOf(1, 2, 3)),
                ),
            ),
        )
        val lines = recordLines(entries)

        assertThat(entries.keys.filter { it.startsWith("raw/") }).containsExactly("raw/slice-1.qmdl")
        assertThat(entries.getValue("raw/slice-1.qmdl")).isEqualTo(filtered)
        assertThat(result.rawFiles).isEqualTo(1)
        assertThat(lines.last()).contains("\"path\":\"raw/slice-1.qmdl\"")
        assertThat(manifestOf(entries).fields["includes_raw"]).isEqualTo(JsonBool(true))
        assertThat(ChainVerifier.verify(lines, nonce, result.chainHead, lines.size, ZipRawFiles(entries)))
            .isInstanceOf(ChainVerification.Ok::class.java)
    }

    @Test
    fun `chosen raw files go in with the unredacted profile, each with its hash record`() = runTest {
        val bytes = byteArrayOf(9, 8, 7, 6)
        val (result, entries) = bundle(input(profile = RedactionProfile.UNREDACTED, raw = listOf(raw("raw/capture.qmdl", bytes))))
        val lines = recordLines(entries)

        assertThat(entries.getValue("raw/capture.qmdl")).isEqualTo(bytes)
        assertThat(result.rawFiles).isEqualTo(1)
        assertThat(lines.last()).contains("\"type\":\"raw_file\"")
        assertThat(manifestOf(entries).fields["includes_raw"]).isEqualTo(JsonBool(true))
        assertThat(ChainVerifier.verify(lines, nonce, result.chainHead, lines.size, ZipRawFiles(entries)))
            .isInstanceOf(ChainVerification.Ok::class.java)

        val tampered = entries + ("raw/capture.qmdl" to byteArrayOf(9, 8, 7, 5))
        val broken = ChainVerifier.verify(lines, nonce, result.chainHead, lines.size, ZipRawFiles(tampered))
        assertThat(broken).isInstanceOf(ChainVerification.Broken::class.java)
        assertThat((broken as ChainVerification.Broken).reason).isEqualTo(BrokenReason.RAW_FILE_HASH)
    }

    @Test
    fun `a raw file that changes between its hash and its copy fails the bundle`() = runTest {
        var reads = 0
        val changing = RawFileSource("raw/a.bin", 1) {
            reads++
            ByteArrayInputStream(byteArrayOf(reads.toByte()))
        }
        val failure = runCatching { bundle(input(profile = RedactionProfile.UNREDACTED, raw = listOf(changing))) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IOException::class.java)
    }

    @Test
    fun `an unsafe or repeated raw path is refused`() = runTest {
        for (paths in listOf(listOf("../x"), listOf("raw/../x"), listOf("/raw/x"), listOf("raw/a", "raw/a"))) {
            val failure = runCatching {
                bundle(input(profile = RedactionProfile.UNREDACTED, raw = paths.map { raw(it, byteArrayOf(1)) }))
            }.exceptionOrNull()
            assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `the manifest records whether the location was included`() = runTest {
        val (_, with) = bundle(input(location = true))
        assertThat(manifestOf(with).fields["includes_location"]).isEqualTo(JsonBool(true))
        val (_, without) = bundle(input(location = false))
        assertThat(manifestOf(without).fields["includes_location"]).isEqualTo(JsonBool(false))
    }

    @Test
    fun `without own identifiers the manifest says they were unknown`() = runTest {
        val (_, entries) = bundle(input(own = OwnIdentifiers.NONE))
        assertThat(manifestOf(entries).fields["own_identifiers_unknown"]).isEqualTo(JsonBool(true))
    }

    @Test
    fun `an empty selection gives a valid empty chain`() = runTest {
        val (result, entries) = bundle(input(list = emptyList()))
        assertThat(result.recordCount).isEqualTo(0)
        assertThat(ChainVerifier.verify(emptyList(), nonce, result.chainHead, 0, ZipRawFiles(entries)))
            .isEqualTo(ChainVerification.Ok(0, result.chainHead))
        assertThat(signatureValid(manifestOf(entries))).isTrue()
    }

    @Test
    fun `a signing failure fails the bundle`() = runTest {
        val failing = EvidenceBundleWriter({ "" }, { _, _ -> }, { ByteArray(0) }, SoftwareSigner(failing = true))
        val failure = runCatching { failing.write(ByteArrayOutputStream(), input()) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(ExportSigningException::class.java)
    }

    @Test
    fun `the output stream stays open after the bundle`() = runTest {
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
            }
        }
        writer.write(out, input())
        assertThat(closed).isFalse()
    }
}
