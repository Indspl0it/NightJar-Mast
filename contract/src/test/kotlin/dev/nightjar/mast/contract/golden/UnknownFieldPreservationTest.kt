package dev.nightjar.mast.contract.golden

import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString.Companion.decodeHex
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A reader built against an older schema minor keeps what it does not know: an unknown body type,
 * an unknown field inside a known body, and an unknown enum value. It decodes them into
 * `unknownFields` and writes the same bytes again, so the store can keep them unchanged and the
 * generic key-value renderer can show them.
 */
class UnknownFieldPreservationTest {

    private val envelope = NormalizedEvent(
        seq = 7L,
        ts_elapsed_ns = 7_000_000_000L,
        sim = 0,
        source = Source.SOURCE_OTA,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
    )

    @Test
    fun unknownBodyTypeKeepsItsBytes() {
        // Field 101 (length-delimited, payload: field 1 = 42) is free for a future body type.
        // Field 150 (varint 1) is an unknown envelope field.
        val unknown = "aa0602082ab00901".decodeHex()
        val input = concat(NormalizedEvent.ADAPTER.encodeByteString(envelope), unknown)

        val decoded = NormalizedEvent.ADAPTER.decode(input)

        assertEquals(emptyList<String>(), setBodies(decoded))
        assertEquals(7L, decoded.seq)
        assertEquals("qualcomm", decoded.backend)
        assertEquals(unknown, decoded.unknownFields)
        assertEquals(input, NormalizedEvent.ADAPTER.encodeByteString(decoded))
    }

    @Test
    fun unknownFieldInsideKnownBodyKeepsItsBytes() {
        val sample = assertNotNull(goldenSamples.getValue("cell_observed").cell_observed)
        // Field 60 (varint 5) is not in CellObserved.
        val extra = "e00305".decodeHex()
        val bodyBytes = concat(CellObserved.ADAPTER.encodeByteString(sample), extra)
        val body = CellObserved.ADAPTER.decode(bodyBytes)
        assertEquals(extra, body.unknownFields)

        val eventBytes = NormalizedEvent.ADAPTER.encodeByteString(envelope.copy(cell_observed = body))
        val decoded = NormalizedEvent.ADAPTER.decode(eventBytes)
        val decodedBody = assertNotNull(decoded.cell_observed)

        assertEquals(extra, decodedBody.unknownFields)
        assertEquals(bodyBytes, CellObserved.ADAPTER.encodeByteString(decodedBody))
        assertEquals(eventBytes, NormalizedEvent.ADAPTER.encodeByteString(decoded))
    }

    @Test
    fun unknownEnumValueKeepsItsBytes() {
        // from_net_type = LTE (3), to_net_type = NR_SA (5), reason = REDIRECT (1), domain = 7.
        // Domain has no value 7 in this schema minor.
        val input = "0803100518012007".decodeHex()

        val decoded = NetTypeChanged.ADAPTER.decode(input)

        assertEquals(NetType.NET_TYPE_LTE, decoded.from_net_type)
        assertEquals(NetType.NET_TYPE_NR_SA, decoded.to_net_type)
        assertEquals(NetTypeChanged.Reason.REASON_REDIRECT, decoded.reason)
        assertEquals(NetTypeChanged.Domain.DOMAIN_UNSPECIFIED, decoded.domain)
        assertEquals("2007".decodeHex(), decoded.unknownFields)
        assertEquals(input, NetTypeChanged.ADAPTER.encodeByteString(decoded))
    }
}
