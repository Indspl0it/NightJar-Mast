package dev.nightjar.mast.contract.gaps

import com.squareup.wire.ProtoAdapter
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.DeviceActivityChanged
import nightjar.contract.v1.Health
import nightjar.contract.v1.HelloAck
import nightjar.contract.v1.MaskPayload
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.ModemRestartEntry
import nightjar.contract.v1.ModemRestartRecord
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PayloadChunk
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SimFileChanged
import nightjar.contract.v1.Subscribe
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Round trips of the event and bridge-protocol fields that close the review gaps.
 *
 * Each new field must encode with its expected field number, decode back to the same value, and
 * read as "unknown" or "not set" in bytes from an older peer that does not send it. The Rust
 * bridge has the same checks with the same bytes, so both sides agree on the wire form.
 */
class ContractGapsRoundTripTest {

    @Test
    fun helloAckRingEpochUsesFieldNine() {
        assertRoundTrip(HelloAck.ADAPTER, HelloAck(ring_epoch = 7L), "4807")
    }

    @Test
    fun helloAckFromAnOlderPeerHasEpochZero() {
        // session_id = 5, the only field an older bridge sets in this sample.
        val ack = HelloAck.ADAPTER.decode("2805".decodeHex())
        assertEquals(5L, ack.session_id)
        assertEquals(0L, ack.ring_epoch)
    }

    @Test
    fun helloAckLargestEpochRoundTrips() {
        // uint64 values above Long.MAX_VALUE are negative in Kotlin and must survive unchanged.
        val ack = HelloAck(ring_epoch = -1L)
        assertEquals(-1L, HelloAck.ADAPTER.decode(HelloAck.ADAPTER.encode(ack)).ring_epoch)
    }

    @Test
    fun helloAckModemRestartsUseFieldTen() {
        val record = ModemRestartRecord(
            generation = 1L,
            count = 2L,
            recent = listOf(
                ModemRestartEntry(elapsed_ns = 3L, wall_ms = 4L, crash_ts_elapsed_ns = 5L, after_crash = true),
            ),
        )
        assertRoundTrip(HelloAck.ADAPTER, HelloAck(modem_restarts = record), "520e080110021a080803100418052001")
    }

    @Test
    fun helloAckFromAnOlderBridgeHasNoModemRestarts() {
        assertNull(HelloAck.ADAPTER.decode("2805".decodeHex()).modem_restarts)
    }

    @Test
    fun helloAckPreviousSessionEndUsesFieldEleven() {
        // The same bytes as the bridge test of this field.
        assertRoundTrip(
            HelloAck.ADAPTER,
            HelloAck(previous_session_end = HelloAck.SessionEnd.SESSION_END_CLIENT_STALLED),
            "5802",
        )
    }

    @Test
    fun helloAckFromAnOlderBridgeHasNoSessionEnd() {
        assertEquals(
            HelloAck.SessionEnd.SESSION_END_UNSPECIFIED,
            HelloAck.ADAPTER.decode("2805".decodeHex()).previous_session_end,
        )
    }

    @Test
    fun modemCrashRestartNumberUsesFieldsSevenAndEight() {
        assertRoundTrip(ModemCrash.ADAPTER, ModemCrash(restart_generation = 9L, restart_count = 4L), "38094004")
    }

    @Test
    fun modemRestartEntryMarkerAndSubsystemUseFieldsSixAndSeven() {
        assertRoundTrip(
            ModemRestartEntry.ADAPTER,
            ModemRestartEntry(crash_marker_seq = 5L, subsystem = "ab"),
            "30053a026162",
        )
    }

    @Test
    fun modemCrashUnseenRestartsUseFieldNine() {
        assertRoundTrip(ModemCrash.ADAPTER, ModemCrash(unseen_restarts = 3), "4803")
    }

    @Test
    fun modemCrashFromAnOlderBridgeHasNoRestartNumber() {
        val crash = ModemCrash.ADAPTER.decode(ByteString.EMPTY)
        assertEquals(0L, crash.restart_generation)
        assertEquals(0L, crash.restart_count)
    }

    @Test
    fun subscribeMaskBudgetKeepsPresence() {
        assertRoundTrip(Subscribe.ADAPTER, Subscribe(mask_budget_bytes_per_s = 300), "28ac02")
        // An explicit 0 is on the wire, so the bridge sees it and uses its default budget.
        assertRoundTrip(Subscribe.ADAPTER, Subscribe(mask_budget_bytes_per_s = 0), "2800")
        assertNull(Subscribe.ADAPTER.decode(ByteString.EMPTY).mask_budget_bytes_per_s)
    }

    @Test
    fun maskPayloadBudgetUsesFieldThree() {
        assertRoundTrip(MaskPayload.ADAPTER, MaskPayload(mask_budget_bytes_per_s = 1), "1801")
        assertNull(MaskPayload.ADAPTER.decode(ByteString.EMPTY).mask_budget_bytes_per_s)
    }

    @Test
    fun healthCountsMaskBudgetFallbacks() {
        assertRoundTrip(Health.ADAPTER, Health(mask_budget_fallbacks = 2), "4802")
        assertEquals(0, Health.ADAPTER.decode(ByteString.EMPTY).mask_budget_fallbacks)
    }

    @Test
    fun payloadChunkFieldsUseTheirNumbers() {
        assertRoundTrip(PayloadChunk.ADAPTER, lastChunk, "0801100118032202abcd")
    }

    @Test
    fun commandChunkUsesFieldSix() {
        val part = Command(id = 4L, kind = Command.Kind.KIND_JOURNAL_SYNC, chunk = PayloadChunk())
        // id 4, kind 19, then an empty chunk message: a first part has only default values.
        assertRoundTrip(Command.ADAPTER, part, "080410133200")
        assertNull(Command.ADAPTER.decode("0804".decodeHex()).chunk, "A payload without a chunk is whole.")
    }

    @Test
    fun commandResultChunkUsesFieldFive() {
        val result = CommandResult(
            id = 4L,
            status = CommandResult.Status.STATUS_OK,
            payload = "01".decodeHex(),
            chunk = lastChunk,
        )
        assertRoundTrip(CommandResult.ADAPTER, result, "080410012201012a0a0801100118032202abcd")
        assertNull(CommandResult.ADAPTER.decode(ByteString.EMPTY).chunk)
    }

    @Test
    fun writeRequestAndResultCarryRequestId() {
        // Field 15 has the one-byte tag 0x78.
        assertRoundTrip(WriteRequest.ADAPTER, WriteRequest(request_id = 9L), "7809")
        assertRoundTrip(WriteResult.ADAPTER, WriteResult(request_id = 9L), "2809")
        // An older peer sends no request_id: 0 tells the app to match by txn_id.
        assertEquals(0L, WriteRequest.ADAPTER.decode("0801".decodeHex()).request_id)
        assertEquals(0L, WriteResult.ADAPTER.decode("0801".decodeHex()).request_id)
    }

    @Test
    fun rejectProtectionRoundTripsEachValue() {
        assertRoundTrip(
            RejectReceived.ADAPTER,
            RejectReceived(protection = RejectReceived.Protection.PROTECTION_PROTECTED),
            "3801",
        )
        assertRoundTrip(
            RejectReceived.ADAPTER,
            RejectReceived(protection = RejectReceived.Protection.PROTECTION_UNPROTECTED),
            "3802",
        )
    }

    @Test
    fun rejectWithoutProtectionIsUnknown() {
        // cause 11 only, as an older producer sends it.
        val reject = RejectReceived.ADAPTER.decode("100b".decodeHex())
        assertEquals(RejectReceived.Protection.PROTECTION_UNSPECIFIED, reject.protection)
        assertFalse(reject.protected_)
        assertEquals(11, reject.cause)
    }

    @Test
    fun rejectWithAFutureProtectionValueReadsAsUnknownAndKeepsItsBytes() {
        // A newer producer could add the value 3. This reader does not know it.
        val bytes = "3803".decodeHex()
        val reject = RejectReceived.ADAPTER.decode(bytes)
        assertEquals(RejectReceived.Protection.PROTECTION_UNSPECIFIED, reject.protection)
        assertEquals(bytes, RejectReceived.ADAPTER.encodeByteString(reject))
    }

    @Test
    fun simFileEfHasTheUserPreferredList() {
        assertRoundTrip(SimFileChanged.ADAPTER, SimFileChanged(ef = SimFileChanged.Ef.EF_PLMNWACT), "080a")
        assertEquals(10, SimFileChanged.Ef.EF_PLMNWACT.value)
    }

    @Test
    fun deviceActivityBodyUsesNumberSixtyThree() {
        val event = NormalizedEvent(
            device_activity_changed = DeviceActivityChanged(
                screen = DeviceActivityChanged.Screen.SCREEN_OFF,
                data_activity = DeviceActivityChanged.DataActivity.DATA_ACTIVITY_IDLE,
            ),
        )
        // The tag of field 63 with wire type 2 is the varint 506: fa 03.
        assertRoundTrip(NormalizedEvent.ADAPTER, event, "fa030408021002")
    }

    @Test
    fun deviceActivityValuesRoundTrip() {
        for (screen in DeviceActivityChanged.Screen.entries) {
            for (activity in DeviceActivityChanged.DataActivity.entries) {
                val body = DeviceActivityChanged(screen = screen, data_activity = activity)
                val decoded = DeviceActivityChanged.ADAPTER.decode(DeviceActivityChanged.ADAPTER.encode(body))
                assertEquals(body, decoded)
            }
        }
    }

    @Test
    fun deviceActivityWithoutValuesIsUnknown() {
        val body = DeviceActivityChanged.ADAPTER.decode(ByteString.EMPTY)
        assertEquals(DeviceActivityChanged.Screen.SCREEN_UNSPECIFIED, body.screen)
        assertEquals(DeviceActivityChanged.DataActivity.DATA_ACTIVITY_UNSPECIFIED, body.data_activity)
    }

    @Test
    fun netTypeReasonZeroIsUnspecified() {
        // The producer rule: an unset reason means "cause unknown".
        assertEquals(
            NetTypeChanged.Reason.REASON_UNSPECIFIED,
            NetTypeChanged.ADAPTER.decode(ByteString.EMPTY).reason,
        )
        assertRoundTrip(
            NetTypeChanged.ADAPTER,
            NetTypeChanged(reason = NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION),
            "1805",
        )
    }

    private val lastChunk = PayloadChunk(
        index = 1,
        last = true,
        total_bytes = 3L,
        sha256 = "abcd".decodeHex(),
    )
}

/** Encodes [message], checks the bytes against [expectedHex], and decodes them again. */
internal fun <M : Any> assertRoundTrip(adapter: ProtoAdapter<M>, message: M, expectedHex: String) {
    val bytes = adapter.encodeByteString(message)
    assertEquals(expectedHex, bytes.hex(), "Wire bytes of $message")
    assertEquals(message, adapter.decode(bytes))
}
