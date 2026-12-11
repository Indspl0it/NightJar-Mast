package dev.nightjar.mast.contract.golden

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString
import org.junit.Test
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Cross-language golden test, Kotlin side. Each body type has one sample event and one golden
 * file with the bytes that Wire writes for it. The Rust check in `contract/golden/rust-check`
 * decodes the same files with prost and must write the same fields again.
 */
class GoldenRoundTripTest {

    @Test
    fun everyBodyTypeHasExactlyOneSample() {
        assertEquals(bodyFieldNames, goldenSamples.keys)
        goldenSamples.forEach { (name, event) ->
            assertEquals(listOf(name), setBodies(event), "sample $name must set only its own body")
        }
    }

    @Test
    fun everySampleSetsTheRequiredEnvelopeFields() {
        goldenSamples.forEach { (name, event) ->
            assertTrue(event.seq > 0L, "seq of $name")
            assertTrue(event.ts_elapsed_ns > 0L, "ts_elapsed_ns of $name")
            assertTrue(event.sim >= -1, "sim of $name")
            assertNotEquals(Source.SOURCE_UNSPECIFIED, event.source, "source of $name")
            assertNotEquals(Source.SOURCE_SUITE, event.source, "source of $name is reserved")
            assertNotEquals(Confidence.CONFIDENCE_UNSPECIFIED, event.confidence, "confidence of $name")
            assertTrue(event.backend.isNotEmpty(), "backend of $name")
            assertNotEquals("suite", event.backend, "backend of $name is reserved")
        }
    }

    @Test
    fun samplesEncodeToTheCommittedGoldenBytes() {
        if (updateGolden) {
            goldenDir.mkdirs()
            goldenSamples.forEach { (name, event) ->
                File(goldenDir, "$name.bin").writeBytes(NormalizedEvent.ADAPTER.encode(event))
            }
            fail("golden files updated, review and run again")
        }
        goldenSamples.forEach { (name, event) ->
            val file = File(goldenDir, "$name.bin")
            assertTrue(file.isFile, "golden file is missing: ${file.path}")
            assertContentEquals(
                file.readBytes(),
                NormalizedEvent.ADAPTER.encode(event),
                "Wire bytes for $name differ from ${file.path}",
            )
        }
    }

    @Test
    fun goldenFilesDecodeToTheSampleAndEncodeToIdenticalBytes() {
        goldenSamples.forEach { (name, sample) ->
            val bytes = File(goldenDir, "$name.bin").readBytes()
            val decoded = NormalizedEvent.ADAPTER.decode(bytes)
            assertEquals(sample, decoded, "decoded golden $name")
            assertEquals(ByteString.EMPTY, decoded.unknownFields, "unknown fields in golden $name")
            assertContentEquals(bytes, NormalizedEvent.ADAPTER.encode(decoded), "re-encoded golden $name")
        }
    }

    @Test
    fun goldenFolderHoldsOnlyOneFilePerBodyType() {
        val files = goldenDir.listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(goldenSamples.keys.map { "$it.bin" }.toSet(), files)
    }

    /**
     * Wire writes map entries in insertion order and prost writes them in key order. Writers must
     * sort map keys, or the two languages give different bytes for the same event.
     */
    @Test
    fun mapKeysMustBeSortedForIdenticalBytes() {
        val unsorted = GenericEvent(
            type = "vendor.example.event",
            fields = mapOf("beta" to "two", "alpha" to "one"),
        )
        val sorted = unsorted.copy(fields = unsorted.fields.toSortedMap())
        assertEquals(unsorted, sorted)
        assertFalse(
            GenericEvent.ADAPTER.encode(unsorted).contentEquals(GenericEvent.ADAPTER.encode(sorted)),
            "Wire must keep insertion order; if it sorts, this rule is no longer needed",
        )
        goldenSamples.values.mapNotNull { it.generic_event }.forEach { event ->
            assertEquals(event.fields.keys.sorted(), event.fields.keys.toList(), "golden map keys")
        }
    }
}
