package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RootBinderServerTest {
    private val calls = FakeTelephonyCalls()
    private var root = true
    private val server = RootBinderServer(calls, isRoot = { root })

    private fun answer(request: RootBinderRequest, id: Long = 5L): WireResponse =
        server.answer(RootBinderCodec.wireOf(id, request))

    @Test
    fun `reads the allowed network types of the subscription in the slot`() {
        calls.masks[12 to NetworkTypeReason.USER] = 0b1101L

        val response = answer(RootBinderRequest.GetAllowedNetworkTypes(1, NetworkTypeReason.USER))

        assertThat(response).isEqualTo(WireResponse(5L, RootBinderWire.STATUS_OK, longValue = 0b1101L))
    }

    @Test
    fun `writes the allowed network types and returns the result of the phone service`() {
        val mask = 0b11011111101111111111L

        val response = answer(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.ENABLE_2G, mask))

        assertThat(response).isEqualTo(WireResponse(5L, RootBinderWire.STATUS_OK, boolValue = true))
        assertThat(calls.masks[11 to NetworkTypeReason.ENABLE_2G]).isEqualTo(mask)
    }

    @Test
    fun `reads and writes settings with and without a subscription`() {
        calls.toggles[RootToggle.NULL_CIPHER_AND_INTEGRITY to null] = false

        assertThat(answer(RootBinderRequest.GetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY)).boolValue).isFalse()
        val write = answer(RootBinderRequest.SetToggle(RootToggle.N1_MODE, enabled = false, slot = 1))

        assertThat(write).isEqualTo(WireResponse(5L, RootBinderWire.STATUS_OK))
        assertThat(calls.toggles[RootToggle.N1_MODE to 12]).isFalse()
    }

    @Test
    fun `an empty slot gives no subscription and calls nothing`() {
        calls.subscriptions.remove(1)

        val response = answer(RootBinderRequest.SetAllowedNetworkTypes(1, NetworkTypeReason.USER, 1L))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
        assertThat(calls.calls).isEmpty()
    }

    @Test
    fun `a helper that is not root calls nothing`() {
        root = false

        val response = answer(RootBinderRequest.GetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NOT_ROOT)
        assertThat(calls.calls).isEmpty()
    }

    @Test
    fun `a throw of the phone service is api_throws with the exception class`() {
        calls.throwType = "java.lang.SecurityException"

        val response = answer(RootBinderRequest.GetAllowedNetworkTypes(0, NetworkTypeReason.USER))

        assertThat(response).isEqualTo(
            WireResponse(5L, RootBinderWire.STATUS_API_THROWS, detail = "java.lang.SecurityException"),
        )
    }

    @Test
    fun `a missing method is api_missing`() {
        calls.missing = true

        val response = answer(RootBinderRequest.GetToggle(RootToggle.SECURITY_ALGORITHMS_UPDATED))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_API_MISSING)
    }

    @Test
    fun `a request outside the fixed calls is invalid and calls nothing`() {
        val response = server.answer(WireRequest(3L, RootBinderWire.OP_GET_ALLOWED, slot = 0, reason = 2))

        assertThat(response).isEqualTo(WireResponse(3L, RootBinderWire.STATUS_INVALID))
        assertThat(calls.calls).isEmpty()
    }

    @Test
    fun `the serve loop answers each frame and ends cleanly at the end of the input`() {
        val input = ByteArrayOutputStream()
        RootBinderWire.writeFrame(input, RootBinderWire.encodeRequest(RootBinderCodec.wireOf(1L, getUser(0))))
        RootBinderWire.writeFrame(input, RootBinderWire.encodeRequest(RootBinderCodec.wireOf(2L, getUser(1))))
        val output = ByteArrayOutputStream()

        val code = server.serve(ByteArrayInputStream(input.toByteArray()), output)

        assertThat(code).isEqualTo(0)
        val answers = ByteArrayInputStream(output.toByteArray())
        val first = RootBinderWire.decodeResponse(checkNotNull(RootBinderWire.readFrame(answers)))
        val second = RootBinderWire.decodeResponse(checkNotNull(RootBinderWire.readFrame(answers)))
        assertThat(first?.id).isEqualTo(1L)
        assertThat(second?.id).isEqualTo(2L)
        assertThat(RootBinderWire.readFrame(answers)).isNull()
    }

    @Test
    fun `the serve loop stops at a broken frame and answers nothing for it`() {
        val input = ByteArrayOutputStream()
        RootBinderWire.writeFrame(input, byteArrayOf(0x48, 0x01))
        RootBinderWire.writeFrame(input, RootBinderWire.encodeRequest(RootBinderCodec.wireOf(2L, getUser(0))))
        val output = ByteArrayOutputStream()

        val code = server.serve(ByteArrayInputStream(input.toByteArray()), output)

        assertThat(code).isEqualTo(1)
        assertThat(output.size()).isEqualTo(0)
        assertThat(calls.calls).isEmpty()
    }

    private fun getUser(slot: Int) = RootBinderRequest.GetAllowedNetworkTypes(slot, NetworkTypeReason.USER)
}
