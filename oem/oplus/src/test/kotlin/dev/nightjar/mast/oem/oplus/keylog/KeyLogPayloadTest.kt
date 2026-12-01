package dev.nightjar.mast.oem.oplus.keylog

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

class KeyLogPayloadTest {
    @Test
    fun `reads every field of a recorded raw message`() {
        val payload = KeyLogPayload.fromEvent(RecordedPayloads.fakeBsBlocked)

        assertThat(payload).isEqualTo(
            KeyLogPayload(
                type = 70,
                errcode = 1850,
                packedSlotAndNetworkType = 3,
                isMessage = 0,
                sim = 0,
                seq = RecordedPayloads.fakeBsBlocked.seq,
                elapsedNanos = RecordedPayloads.fakeBsBlocked.ts_elapsed_ns,
                wallMillis = RecordedPayloads.fakeBsBlocked.ts_wall_ms,
            ),
        )
    }

    @Test
    fun `missing or unreadable type or errcode is not a payload`() {
        assertThat(KeyLogPayload.fromEvent(raw(mapOf("errcode" to "1")))).isNull()
        assertThat(KeyLogPayload.fromEvent(raw(mapOf("type" to "70")))).isNull()
        assertThat(KeyLogPayload.fromEvent(raw(mapOf("type" to "seventy", "errcode" to "1")))).isNull()
        assertThat(KeyLogPayload.fromEvent(raw(mapOf("type" to "70", "errcode" to "99999999999")))).isNull()
        assertThat(KeyLogPayload.fromEvent(raw(emptyMap()))).isNull()
    }

    @Test
    fun `optional fields read as null when absent or unreadable`() {
        val payload = KeyLogPayload.fromEvent(raw(mapOf("type" to " 70 ", "errcode" to "5", "is_message" to "x")))

        assertThat(payload?.type).isEqualTo(70)
        assertThat(payload?.packedSlotAndNetworkType).isNull()
        assertThat(payload?.isMessage).isNull()
    }

    @Test
    fun `other sources, bodies and generic types are not payloads`() {
        val okFields = mapOf("type" to "70", "errcode" to "1")

        assertThat(KeyLogPayload.fromEvent(raw(okFields).copy(source = Source.SOURCE_HAL3))).isNull()
        assertThat(KeyLogPayload.fromEvent(raw(okFields, genericType = "other"))).isNull()
        val normalized = NormalizedEvent(source = Source.SOURCE_OKL, fake_bs_blocked = FakeBsBlocked())
        assertThat(KeyLogPayload.fromEvent(normalized)).isNull()
    }

    @Test
    fun `a sim outside the slot range reads as the whole device`() {
        val okFields = mapOf("type" to "70", "errcode" to "1")

        assertThat(KeyLogPayload.fromEvent(raw(okFields).copy(sim = 8))?.sim).isEqualTo(-1)
        assertThat(KeyLogPayload.fromEvent(raw(okFields).copy(sim = -7))?.sim).isEqualTo(-1)
        assertThat(KeyLogPayload.fromEvent(raw(okFields).copy(sim = 7))?.sim).isEqualTo(7)
    }

    private fun raw(
        fields: Map<String, String>,
        genericType: String = "oplus_keylog",
    ): NormalizedEvent = NormalizedEvent(
        source = Source.SOURCE_OKL,
        generic_event = GenericEvent(type = genericType, fields = fields),
    )
}
