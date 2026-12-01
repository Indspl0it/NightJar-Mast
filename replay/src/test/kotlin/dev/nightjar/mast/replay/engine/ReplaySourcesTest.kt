package dev.nightjar.mast.replay.engine

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReplaySourcesTest {

    // --- Length-delimited protobuf ---------------------------------------------------------------

    @Test
    fun `delimited frames give their events in order`() = runTest {
        val a = identityRequest(1, 10 * SECOND_NS)
        val b = reject(2, 11 * SECOND_NS)
        val bytes = delimited(NormalizedEvent.ADAPTER.encode(a), NormalizedEvent.ADAPTER.encode(b))

        val inputs = DelimitedEventSource({ ByteArrayInputStream(bytes) }).inputs().toList()

        assertThat(inputs).containsExactly(ReplayInput.Event(a), ReplayInput.Event(b)).inOrder()
    }

    @Test
    fun `a frame that does not decode is undecodable and the next frame still reads`() = runTest {
        val good = reject(2, 11 * SECOND_NS)
        // Field 1 as a varint with no value byte: the frame ends inside the field.
        val bytes = delimited(byteArrayOf(0x08), NormalizedEvent.ADAPTER.encode(good))

        val inputs = DelimitedEventSource({ ByteArrayInputStream(bytes) }).inputs().toList()

        assertThat(inputs).hasSize(2)
        assertThat(inputs[0]).isInstanceOf(ReplayInput.Undecodable::class.java)
        assertThat(inputs[1]).isEqualTo(ReplayInput.Event(good))
    }

    @Test
    fun `an empty delimited file gives nothing`() = runTest {
        assertThat(DelimitedEventSource({ ByteArrayInputStream(ByteArray(0)) }).inputs().toList()).isEmpty()
    }

    @Test
    fun `a delimited file that ends inside a frame fails`() = runTest {
        val bytes = delimited(NormalizedEvent.ADAPTER.encode(reject(1, SECOND_NS))).dropLast(1).toByteArray()

        val failure = runCatching { DelimitedEventSource({ ByteArrayInputStream(bytes) }).inputs().toList() }.exceptionOrNull()

        assertThat(failure).isInstanceOf(ReplayException::class.java)
    }

    @Test
    fun `a frame longer than the limit fails before it is read`() = runTest {
        val bytes = delimited(ByteArray(64))

        val failure = runCatching {
            DelimitedEventSource({ ByteArrayInputStream(bytes) }, maxEventBytes = 32).inputs().toList()
        }.exceptionOrNull()

        assertThat(failure).isInstanceOf(ReplayException::class.java)
        assertThat(failure?.message).contains("limit")
    }

    @Test
    fun `a length varint longer than five bytes fails`() = runTest {
        val bytes = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01)

        val failure = runCatching { DelimitedEventSource({ ByteArrayInputStream(bytes) }).inputs().toList() }.exceptionOrNull()

        assertThat(failure).isInstanceOf(ReplayException::class.java)
    }

    // --- NDJSON ----------------------------------------------------------------------------------

    @Test
    fun `NDJSON lines give events, skip blank lines and mark broken lines`() = runTest {
        val text = buildString {
            append("""{"context": {"note": "skipped"}}""").append('\n')
            append("""{"seq":"1","tsElapsedNs":"1000","sim":0,"identityRequested":{"identityType":"IDENTITY_TYPE_IMSI"}}""").append('\n')
            append('\n')
            append("not json").append("\r\n")
        }

        val inputs = NdjsonEventSource({ StringReader(text) }, fixtureLines).inputs().toList()

        assertThat(inputs).hasSize(2)
        val event = (inputs[0] as ReplayInput.Event).event
        assertThat(event.ts_elapsed_ns).isEqualTo(1000L)
        assertThat(event.identity_requested?.identity_type).isEqualTo(IdentityType.IDENTITY_TYPE_IMSI)
        assertThat((inputs[1] as ReplayInput.Undecodable).reason).startsWith("line 4")
    }

    @Test
    fun `an NDJSON line longer than the limit fails`() = runTest {
        val text = "x".repeat(100)

        val failure = runCatching {
            NdjsonEventSource({ StringReader(text) }, fixtureLines, maxLineChars = 10).inputs().toList()
        }.exceptionOrNull()

        assertThat(failure).isInstanceOf(ReplayException::class.java)
    }

    // --- Evidence bundle -------------------------------------------------------------------------

    @Test
    fun `bundle event records decode, SIM row IDs become slots and boots are numbered`() = runTest {
        val body = IdentityRequested.ADAPTER.encodeByteString(IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI))
        val records = listOf(
            record(0, "header", """{"format":1}"""),
            record(1, "event", eventData(boot = "b1", seq = 1, ns = 1_000, sim = "42", payload = hex(body))),
            record(2, "event", eventData(boot = "b1", seq = 2, ns = 2_000, sim = "null", payload = hex(body))),
            record(3, "event", eventData(boot = "b2", seq = 1, ns = 500, sim = "77", payload = hex(body))),
            record(4, "event", eventData(boot = "b2", seq = 2, ns = 600, sim = "42", payload = hex(body))),
            record(5, "gap", """{"cause":"reboot","sim_id":77,"start_ms":1,"end_ms":2}"""),
        )

        val inputs = BundleEventSource({ ByteArrayInputStream(zip(records)) }).inputs().toList()

        val events = inputs.filterIsInstance<ReplayInput.Event>()
        assertThat(events.map { it.event.sim }).containsExactly(0, -1, 1, 0).inOrder()
        assertThat(events.map { it.boot }).containsExactly(0, 0, 1, 1).inOrder()
        assertThat(events.map { it.event.ts_elapsed_ns }).containsExactly(1_000L, 2_000L, 500L, 600L).inOrder()
        assertThat(events.all { it.event.identity_requested?.identity_type == IdentityType.IDENTITY_TYPE_IMSI }).isTrue()
        assertThat(inputs.last()).isEqualTo(ReplayInput.Gap(sim = 1, cause = "reboot"))
    }

    @Test
    fun `a redacted or broken bundle event is undecodable`() = runTest {
        val records = listOf(
            record(1, "event", eventData(boot = "b1", seq = 1, ns = 1_000, sim = "1", payload = "null")),
            record(2, "event", eventData(boot = "b1", seq = 2, ns = 2_000, sim = "1", payload = "\"zz\"")),
            "{ not json",
        )

        val inputs = BundleEventSource({ ByteArrayInputStream(zip(records)) }).inputs().toList()

        assertThat(inputs).hasSize(3)
        assertThat(inputs.all { it is ReplayInput.Undecodable }).isTrue()
    }

    @Test
    fun `a bundle without the records file fails`() = runTest {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }

        val failure = runCatching { BundleEventSource({ ByteArrayInputStream(out.toByteArray()) }).inputs().toList() }
            .exceptionOrNull()

        assertThat(failure).isInstanceOf(ReplayException::class.java)
    }

    @Test
    fun `a bundle replays through the engine`() = runTest {
        val body = IdentityRequested.ADAPTER.encodeByteString(IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI))
        val records = listOf(record(1, "event", eventData(boot = "b1", seq = 1, ns = 10 * SECOND_NS, sim = "5", payload = hex(body))))

        val result = ReplayEngine(appParts()).run(BundleEventSource({ ByteArrayInputStream(zip(records)) }), only(FORCING_REJECT))

        assertThat(result.stats.eventsReplayed).isEqualTo(1L)
        assertThat(result.stats.eventsUndecodable).isEqualTo(0L)
    }

    private fun record(index: Int, type: String, data: String): String =
        """{"data":$data,"hash":"00","i":$index,"prev":"00","ts":1,"type":"$type"}"""

    /** An event record body as the store export writes it. [sim] and [payload] are JSON text. */
    private fun eventData(boot: String, seq: Long, ns: Long, sim: String, payload: String): String =
        """{"backend":"qualcomm","boot_id":"$boot","cell_key":null,"confidence":1,""" +
            """"payload_hex":$payload,"raw_refs_hex":null,"schema_version":1,"seq":$seq,"sim_id":$sim,""" +
            """"source":3,"ts_elapsed_ns":"$ns","ts_ms":$BASE_WALL_MS,"type":12}"""

    private fun hex(bytes: okio.ByteString): String = "\"${bytes.hex()}\""

    private fun zip(lines: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(BundleEventSource.RECORDS))
            zip.write(lines.joinToString("\n", postfix = "\n").toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }
}
