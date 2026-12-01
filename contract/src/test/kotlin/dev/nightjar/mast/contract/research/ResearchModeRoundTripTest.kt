package dev.nightjar.mast.contract.research

import nightjar.contract.v1.Command
import nightjar.contract.v1.ResearchModePayload
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Round trips of the research-mode command. The Rust bridge has the same checks with the same
 * bytes (`bridge/crates/nj-ipc/tests/research`), so both sides agree on the wire form.
 */
class ResearchModeRoundTripTest {

    @Test
    fun onEncodesAllThreeFields() {
        val payload = ResearchModePayload(on = true, sent_elapsed_ns = 1_000_000_000L, valid_ms = 30_000)
        val bytes = ResearchModePayload.ADAPTER.encode(payload)

        assertEquals("08011080" + "94ebdc03" + "18b0ea01", ByteString.of(*bytes).hex())
        assertEquals(payload, ResearchModePayload.ADAPTER.decode(bytes))
    }

    @Test
    fun offOmitsTheFlag() {
        val payload = ResearchModePayload(on = false, sent_elapsed_ns = 1_000_000_000L, valid_ms = 30_000)
        val bytes = ResearchModePayload.ADAPTER.encode(payload)

        assertEquals("1080" + "94ebdc03" + "18b0ea01", ByteString.of(*bytes).hex())
        assertEquals(payload, ResearchModePayload.ADAPTER.decode(bytes))
    }

    @Test
    fun emptyBytesReadAsOff() {
        val payload = ResearchModePayload.ADAPTER.decode(ByteString.EMPTY)

        assertFalse(payload.on)
        assertEquals(0L, payload.sent_elapsed_ns)
        assertEquals(0, payload.valid_ms)
        assertEquals(0, ResearchModePayload.ADAPTER.encode(ResearchModePayload()).size)
    }

    @Test
    fun largestValuesRoundTrip() {
        // uint32 values above Int.MAX_VALUE are negative in Kotlin and must survive unchanged.
        val payload = ResearchModePayload(on = true, sent_elapsed_ns = Long.MAX_VALUE, valid_ms = -1)
        val bytes = ResearchModePayload.ADAPTER.encode(payload)

        assertEquals("0801" + "10ffffffffffffffff7f" + "18ffffffff0f", ByteString.of(*bytes).hex())
        assertEquals(payload, ResearchModePayload.ADAPTER.decode(bytes))
    }

    @Test
    fun commandKindIsTwentyTwo() {
        val command = Command(id = 1L, kind = Command.Kind.KIND_RESEARCH_MODE)

        assertEquals(22, Command.Kind.KIND_RESEARCH_MODE.value)
        assertEquals("08011016", ByteString.of(*Command.ADAPTER.encode(command)).hex())
        assertEquals(command, Command.ADAPTER.decode("08011016".decodeHex()))
    }
}
