package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.redact.RedactFixture.ICCID
import dev.nightjar.mast.store.export.redact.RedactFixture.IMEI
import dev.nightjar.mast.store.export.redact.RedactFixture.IMSI
import dev.nightjar.mast.store.export.redact.RedactFixture.MSISDN_DIGITS
import dev.nightjar.mast.store.export.redact.RedactFixture.ascii
import dev.nightjar.mast.store.export.redact.RedactFixture.bcd
import dev.nightjar.mast.store.export.redact.RedactFixture.hex
import dev.nightjar.mast.store.export.redact.RedactFixture.mobileIdentity
import dev.nightjar.mast.store.export.redact.RedactFixture.tbcd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The own subscriber identity, device identity, SIM card number and phone number are planted in
 * events, F3 lines and raw frames, in every form the engine knows. After the default redaction the
 * canonical output holds none of them in any form.
 */
class SeededIdentifierCorpusTest {

    private val engine = RedactionEngine(RedactionProfile.DEFAULT, RedactFixture.own())

    private val national = MSISDN_DIGITS.takeLast(10)

    /** Bytes that hold every identifier in each byte form. */
    private val seededBytes: ByteArray =
        byteArrayOf(0x0a, 0x08) + mobileIdentity(IMSI, 0x1) +
            byteArrayOf(0x12, 0x08) + mobileIdentity(IMEI, 0x2) +
            byteArrayOf(0x1a, 0x0a) + tbcd(ICCID) +
            byteArrayOf(0x22, 0x07, 0x91.toByte()) + tbcd(MSISDN_DIGITS) +
            byteArrayOf(0x2a) + tbcd(national) +
            byteArrayOf(0x32) + bcd(IMSI) +
            byteArrayOf(0x3a) + ascii("imsi=$IMSI imei=$IMEI") +
            byteArrayOf(0x42) + ascii(RedactFixture.valueHex(IMEI).uppercase()) +
            byteArrayOf(0x4a) + java.math.BigInteger(ICCID).toByteArray() +
            byteArrayOf(0x52, 0x00)

    private val corpus: List<CollectedRecord> = listOf(
        // Events: the identifiers in the event body bytes, in a structure field and as an integer.
        CollectedRecord(
            "event",
            1_000,
            JsonObject(
                "id" to JsonInt(1),
                "source" to JsonInt(1),
                "type" to JsonInt(7),
                "payload_hex" to JsonString(hex(seededBytes)),
                "raw_refs_hex" to JsonString(hex(ascii(ICCID))),
                "qdb_ref" to JsonString("ref-$IMSI"),
                "cell_key" to JsonNull,
                "seq" to JsonInt(IMEI.toLong()),
            ),
        ),
        // F3 lines: decoded text from the modem, with separators, hex text and percent escapes.
        CollectedRecord(
            "raw_frame",
            2_000,
            JsonObject(
                "text" to JsonString("nas_reg.c 120 attach imsi $IMSI imei ${IMEI.chunked(4).joinToString(" ")}"),
                "args" to JsonArray(
                    listOf(
                        JsonString("iccid=${ICCID.chunked(5).joinToString("-")}"),
                        JsonString("msisdn +1 (555) 010-0001"),
                        JsonString("dump ${hex(mobileIdentity(IMSI, 0x1))}"),
                        JsonString("val 0x${RedactFixture.valueHex(IMSI).uppercase()}"),
                        JsonString("q=" + RedactFixture.percentEncoded(IMEI)),
                        JsonInt(ICCID.take(15).toLong()),
                    ),
                ),
            ),
        ),
        // Raw frames: the frame bytes and an odd nibble offset in hex.
        CollectedRecord(
            "raw_frame",
            3_000,
            JsonObject(
                "frame_hex" to JsonString(hex(seededBytes.reversedArray()) + hex(seededBytes)),
                "odd_hex" to JsonString("0$IMSI${national}00"),
                "len" to JsonInt(seededBytes.size.toLong()),
            ),
        ),
        // Free-text fields of known types.
        CollectedRecord(
            "journal",
            4_000,
            JsonObject(
                "abort_reason" to JsonString("sim $ICCID number $national"),
                "new_value_hex" to JsonString(hex(tbcd(IMSI))),
                "target" to JsonString("sim/$IMSI"),
            ),
        ),
        CollectedRecord(
            "download",
            5_000,
            JsonObject("path" to JsonString("/v1?id=" + RedactFixture.percentEncoded(MSISDN_DIGITS)), "host" to JsonString("tiles.example.org")),
        ),
    )

    @Test
    fun defaultRedactionLeavesNoOwnIdentifierInAnyForm() {
        val results = corpus.map { engine.redact(it) }
        val kept = results.filterIsInstance<RedactionResult.Kept>()
        // Nothing is dropped: the zero-match result must come from redaction, not from dropping.
        assertEquals(corpus.size, kept.size)

        val text = kept.joinToString("\n") { Jcs.serialize(it.record.data) }.lowercase()
        val compact = text.filter { it !in " -./()" }

        val hits = ArrayList<String>()
        for (digits in RedactFixture.ALL_DIGIT_FORMS) {
            if (digits in compact) hits += "decimal $digits"
            if (RedactFixture.percentEncoded(digits).lowercase() in text) hits += "percent $digits"
        }
        for (digits in listOf(IMSI, IMEI, IMEI.take(14), ICCID, MSISDN_DIGITS, national)) {
            for (form in RedactFixture.hexForms(digits)) {
                if (form in text) hits += "hex $form of $digits"
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun corpusReallyHoldsTheIdentifiersBeforeRedaction() {
        val text = corpus.joinToString("\n") { Jcs.serialize(it.data) }.lowercase()
        assertTrue(IMSI in text)
        assertTrue(hex(tbcd(IMSI.drop(1))) in text)
        assertTrue(hex(tbcd(ICCID.take(18))) in text)
        assertTrue(hex(tbcd(national)) in text)
        assertTrue(RedactFixture.valueHex(IMSI) in text)
    }

    @Test
    fun maskedValuesAreCounted() {
        val total = corpus.sumOf { (engine.redact(it) as RedactionResult.Kept).maskedValues }
        assertTrue(total >= corpus.size)
    }
}
