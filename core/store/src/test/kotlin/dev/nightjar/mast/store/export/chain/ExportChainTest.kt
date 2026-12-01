package dev.nightjar.mast.store.export.chain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExportChainTest {
    private val nonce = "test-nonce-0001"

    // Values computed with an independent Python implementation of the same algorithm.
    private val genesisHex = "7df47d779b1b33af4fcee8d85041fa76f694254410f82ddfc2835afa8a903c78"
    private val goldenLines = listOf(
        """{"data":{"a":"x","b":2},"hash":"b0be7a8f2d149359f0e88b563f163638a5f8a8a4a65b0820b485e310728cd1b8","i":0,"prev":"7df47d779b1b33af4fcee8d85041fa76f694254410f82ddfc2835afa8a903c78","ts":1000,"type":"event"}""",
        """{"data":{"n":[1,2],"plmn":"001-01"},"hash":"8d776a88bc65c59e06e2d19546b03fe04a64781677751dbf226d8125d34380f6","i":1,"prev":"b0be7a8f2d149359f0e88b563f163638a5f8a8a4a65b0820b485e310728cd1b8","ts":2000,"type":"cell"}""",
        """{"data":{},"hash":"1c96d2c0dd13dfe2593a68997310d3bba89b6737260787f3c4f2acd7f2d04310","i":2,"prev":"8d776a88bc65c59e06e2d19546b03fe04a64781677751dbf226d8125d34380f6","ts":3000,"type":"gap"}""",
    )
    private val goldenHead = "1c96d2c0dd13dfe2593a68997310d3bba89b6737260787f3c4f2acd7f2d04310"

    private class MapRawFiles(private val files: Map<String, ByteArray>) : BundleRawFiles {
        override val paths: Set<String> get() = files.keys
        override fun read(path: String): ByteArray? = files[path]
    }

    private fun check(
        lines: List<String>,
        nonce: String = this.nonce,
        head: String = goldenHead,
        count: Int = 3,
        raw: BundleRawFiles = NoRawFiles,
    ) = ChainVerifier.verify(lines, nonce, head, count, raw)

    private fun appendGolden(builder: ChainBuilder): List<ChainRecord> = listOf(
        builder.append("event", 1000, JsonObject("b" to JsonInt(2), "a" to JsonString("x"))),
        builder.append("cell", 2000, JsonObject("plmn" to JsonString("001-01"), "n" to JsonArray(listOf(JsonInt(1), JsonInt(2))))),
        builder.append("gap", 3000, JsonObject(emptyMap())),
    )

    private fun buildGolden(): List<ChainRecord> = appendGolden(ChainBuilder(nonce))

    @Test
    fun firstRecordLinksToTheHashOfTheFormatLabelAndTheNonce() {
        assertEquals(genesisHex, ChainBuilder(nonce).head)
        assertEquals(genesisHex, buildGolden()[0].prev)
    }

    @Test
    fun builderMatchesTheIndependentGoldenChain() {
        val records = buildGolden()
        assertEquals(goldenLines, records.map { it.toLine() })
        assertEquals(goldenHead, records.last().hash)
    }

    @Test
    fun eachRecordLinksToTheHashBefore() {
        val records = buildGolden()
        assertEquals(records[0].hash, records[1].prev)
        assertEquals(records[1].hash, records[2].prev)
    }

    @Test
    fun builderTracksCountAndHead() {
        val builder = ChainBuilder(nonce)
        assertEquals(0L, builder.count)
        builder.append("gap", 1, JsonObject(emptyMap()))
        assertEquals(1L, builder.count)
        assertTrue(builder.head != genesisHex)
    }

    @Test
    fun retiredAndUnknownTypesAreNeverWritten() {
        val builder = ChainBuilder(nonce)
        for (type in listOf("note", "suite_event", "", "Event")) {
            assertFailsWith<IllegalArgumentException>(type) { builder.append(type, 1, JsonObject(emptyMap())) }
        }
        assertEquals(0L, builder.count)
    }

    @Test
    fun everyAllowedTypeIsAccepted() {
        val builder = ChainBuilder(nonce)
        for (type in RECORD_TYPES) builder.append(type, 1, JsonObject(emptyMap()))
        assertEquals(13L, builder.count)
    }

    @Test
    fun verifierAcceptsTheGoldenChain() {
        assertEquals(ChainVerification.Ok(3, goldenHead), check(goldenLines))
    }

    @Test
    fun verifierAcceptsAnEmptyChainThatTheManifestAlsoCallsEmpty() {
        assertEquals(ChainVerification.Ok(0, genesisHex), check(emptyList(), head = genesisHex, count = 0))
    }

    @Test
    fun emptyChainFailsWhenTheManifestListsRecords() {
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.COUNT_MISMATCH),
            check(emptyList(), head = genesisHex, count = 3),
        )
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.HEAD_MISMATCH),
            check(emptyList(), head = goldenHead, count = 0),
        )
    }

    @Test
    fun verifierAcceptsALongBuilderChain() {
        val builder = ChainBuilder(nonce)
        val lines = (0 until 200).map { builder.append("sample", it.toLong(), JsonObject("v" to JsonInt(it.toLong()))).toLine() }
        assertEquals(ChainVerification.Ok(200, builder.head), check(lines, head = builder.head, count = 200))
    }

    @Test
    fun changedDataReportsThatRecord() {
        val tampered = goldenLines.toMutableList()
        tampered[1] = tampered[1].replace("\"001-01\"", "\"001-02\"")
        assertEquals(ChainVerification.Broken(1, BrokenReason.WRONG_HASH), check(tampered))
    }

    @Test
    fun changedHashCharacterReportsThatRecord() {
        val tampered = goldenLines.toMutableList()
        tampered[0] = tampered[0].replace("b0be7a8f", "c0be7a8f")
        // The record's own hash is wrong, so record 0 fails first.
        assertEquals(ChainVerification.Broken(0, BrokenReason.WRONG_HASH), check(tampered))
    }

    @Test
    fun changedTimestampInTheLastRecordReportsTheLastIndex() {
        val tampered = goldenLines.toMutableList()
        tampered[2] = tampered[2].replace("\"ts\":3000", "\"ts\":3001")
        assertEquals(ChainVerification.Broken(2, BrokenReason.WRONG_HASH), check(tampered))
    }

    @Test
    fun wrongNonceBreaksTheFirstRecord() {
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.WRONG_PREV),
            check(goldenLines, nonce = "another-nonce"),
        )
    }

    @Test
    fun removedMiddleRecordIsFound() {
        val tampered = listOf(goldenLines[0], goldenLines[2])
        assertEquals(ChainVerification.Broken(1, BrokenReason.WRONG_INDEX), check(tampered))
    }

    @Test
    fun swappedRecordsAreFound() {
        val tampered = listOf(goldenLines[1], goldenLines[0], goldenLines[2])
        assertEquals(ChainVerification.Broken(0, BrokenReason.WRONG_INDEX), check(tampered))
    }

    @Test
    fun cutTailIsFoundThroughTheManifestCount() {
        assertEquals(ChainVerification.Broken(2, BrokenReason.COUNT_MISMATCH), check(goldenLines.take(2)))
    }

    @Test
    fun cutTailIsFoundThroughTheManifestHeadWhenTheCountWasEdited() {
        assertEquals(
            ChainVerification.Broken(2, BrokenReason.HEAD_MISMATCH),
            check(goldenLines.take(2), count = 2),
        )
    }

    @Test
    fun extraTailRecordIsFoundThroughTheManifestCount() {
        val builder = ChainBuilder(nonce)
        appendGolden(builder)
        val extra = builder.append("gap", 4000, JsonObject(emptyMap())).toLine()
        val lines = goldenLines + extra
        assertEquals(ChainVerification.Broken(4, BrokenReason.COUNT_MISMATCH), check(lines))
        assertEquals(ChainVerification.Broken(4, BrokenReason.HEAD_MISMATCH), check(lines, count = 4))
    }

    @Test
    fun whiteSpaceChangeIsNotCanonical() {
        val tampered = goldenLines.toMutableList()
        tampered[0] = tampered[0].replace("\"i\":0", "\"i\": 0")
        assertEquals(ChainVerification.Broken(0, BrokenReason.NOT_CANONICAL), check(tampered))
    }

    @Test
    fun brokenTextIsNotJson() {
        val tampered = goldenLines.toMutableList()
        tampered[2] = tampered[2].dropLast(1)
        assertEquals(ChainVerification.Broken(2, BrokenReason.NOT_JSON), check(tampered))
    }

    @Test
    fun missingOrExtraFieldsAreRejected() {
        val extra = goldenLines[0].replace("{\"data\"", "{\"aa\":1,\"data\"")
        assertEquals(ChainVerification.Broken(0, BrokenReason.BAD_FIELDS), check(listOf(extra)))
        val missing = """{"data":{},"i":0,"prev":"$genesisHex","ts":1,"type":"gap"}"""
        assertEquals(ChainVerification.Broken(0, BrokenReason.BAD_FIELDS), check(listOf(missing)))
        assertEquals(ChainVerification.Broken(0, BrokenReason.BAD_FIELDS), check(listOf("[]")))
    }

    @Test
    fun retiredTypeInAChainIsRejected() {
        val prev = ChainHash.genesis(nonce)
        val record = ChainRecord(0, "note", 1, JsonObject(emptyMap()), ChainHash.toHex(prev), "")
        val hash = ChainHash.toHex(ChainHash.link(prev, record.withoutHash()))
        val line = record.copy(hash = hash).toLine()
        assertEquals(ChainVerification.Broken(0, BrokenReason.UNKNOWN_TYPE), check(listOf(line)))
    }

    private val rawBytes = "synthetic raw bytes".toByteArray()
    private val rawSha = ChainHash.toHex(ChainHash.sha256(rawBytes))

    private fun rawRecord(builder: ChainBuilder, path: String, sha: String = rawSha): String = builder.append(
        "raw_file",
        5,
        JsonObject("path" to JsonString(path), "sha256" to JsonString(sha)),
    ).toLine()

    @Test
    fun listedRawFileWithTheRightHashPasses() {
        val builder = ChainBuilder(nonce)
        val line = rawRecord(builder, "raw/frames-0001.bin")
        val raw = MapRawFiles(mapOf("raw/frames-0001.bin" to rawBytes))
        assertEquals(ChainVerification.Ok(1, builder.head), check(listOf(line), head = builder.head, count = 1, raw = raw))
    }

    @Test
    fun nestedRawPathUnderRawIsAccepted() {
        val builder = ChainBuilder(nonce)
        val line = rawRecord(builder, "raw/sim1/frames-0001.bin")
        val raw = MapRawFiles(mapOf("raw/sim1/frames-0001.bin" to rawBytes))
        assertEquals(ChainVerification.Ok(1, builder.head), check(listOf(line), head = builder.head, count = 1, raw = raw))
    }

    @Test
    fun changedRawFileIsFound() {
        val builder = ChainBuilder(nonce)
        val line = rawRecord(builder, "raw/frames-0001.bin")
        val changed = rawBytes.copyOf()
        changed[0] = 0
        val raw = MapRawFiles(mapOf("raw/frames-0001.bin" to changed))
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.RAW_FILE_HASH),
            check(listOf(line), head = builder.head, count = 1, raw = raw),
        )
    }

    @Test
    fun missingRawFileIsFound() {
        val builder = ChainBuilder(nonce)
        val line = rawRecord(builder, "raw/frames-0001.bin")
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.RAW_FILE_MISSING),
            check(listOf(line), head = builder.head, count = 1, raw = NoRawFiles),
        )
    }

    @Test
    fun unlistedRawFileIsFound() {
        val builder = ChainBuilder(nonce)
        val line = rawRecord(builder, "raw/frames-0001.bin")
        val raw = MapRawFiles(mapOf("raw/frames-0001.bin" to rawBytes, "raw/extra.bin" to rawBytes))
        assertEquals(
            ChainVerification.Broken(1, BrokenReason.RAW_FILE_UNLISTED),
            check(listOf(line), head = builder.head, count = 1, raw = raw),
        )
    }

    @Test
    fun rawFilesWithNoRecordAtAllAreFound() {
        val raw = MapRawFiles(mapOf("raw/extra.bin" to rawBytes))
        assertEquals(
            ChainVerification.Broken(0, BrokenReason.RAW_FILE_UNLISTED),
            check(emptyList(), head = genesisHex, count = 0, raw = raw),
        )
    }

    @Test
    fun duplicateRawFileRecordIsFound() {
        val builder = ChainBuilder(nonce)
        val first = rawRecord(builder, "raw/a.bin")
        val second = rawRecord(builder, "raw/a.bin")
        val raw = MapRawFiles(mapOf("raw/a.bin" to rawBytes))
        assertEquals(
            ChainVerification.Broken(1, BrokenReason.RAW_FILE_PATH),
            check(listOf(first, second), head = builder.head, count = 2, raw = raw),
        )
    }

    @Test
    fun unsafeRawPathsAreRejectedEvenWhenTheFileExists() {
        val backslash = 92.toChar()
        val paths = listOf(
            "/raw/a.bin", "/etc/passwd", "C:/raw/a.bin", "raw/../manifest.json", "raw/..", "raw/./a.bin",
            "raw//a.bin", "manifest.json", "records.jsonl", "rawx/a.bin", "raw/", "raw", "../raw/a.bin",
            "raw/dir/../../x", "raw/a" + backslash + "b.bin", "raw/a.bin/",
        )
        for (path in paths) {
            val builder = ChainBuilder(nonce)
            val line = rawRecord(builder, path)
            val raw = MapRawFiles(mapOf(path to rawBytes))
            assertEquals(
                ChainVerification.Broken(0, BrokenReason.RAW_FILE_PATH),
                check(listOf(line), head = builder.head, count = 1, raw = raw),
                "accepted path: $path",
            )
        }
    }

    @Test
    fun hexHelpersRoundTripAndRejectBadText() {
        val bytes = ChainHash.sha256("abc".toByteArray())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ChainHash.toHex(bytes))
        assertTrue(ChainHash.fromHex(ChainHash.toHex(bytes))!!.contentEquals(bytes))
        assertEquals(null, ChainHash.fromHex("BA7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
        assertEquals(null, ChainHash.fromHex("ba78"))
    }
}
