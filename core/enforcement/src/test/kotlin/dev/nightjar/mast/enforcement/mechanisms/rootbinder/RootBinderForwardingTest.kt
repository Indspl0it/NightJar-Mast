package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderForwardingTest {
    private class MmiCalls : TelephonyCalls {
        val mmis = mutableListOf<Pair<Int, String>>()

        override fun subscriptionOf(slot: Int): Int? = if (slot == 1) 12 else null

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun handleMmi(subId: Int, dialString: String): Boolean {
            mmis += subId to dialString
            return true
        }
    }

    private val calls = MmiCalls()
    private val server = RootBinderServer(calls, isRoot = { true })

    @Test
    fun `the erase sends only the fixed code to the subscription of the slot`() {
        val response = server.answer(RootBinderCodec.wireOf(4L, RootBinderRequest.EraseForwarding(1)))

        assertThat(response.boolValue).isTrue()
        assertThat(calls.mmis).containsExactly(12 to "##21#")
    }

    @Test
    fun `the erase request travels on the wire and back`() {
        val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(9L, RootBinderRequest.EraseForwarding(0)))
        val wire = RootBinderWire.decodeRequest(bytes)

        assertThat(RootBinderCodec.requestOf(wire!!)).isEqualTo(RootBinderRequest.EraseForwarding(0))
    }

    @Test
    fun `an empty slot sends nothing`() {
        val response = server.answer(RootBinderCodec.wireOf(4L, RootBinderRequest.EraseForwarding(0)))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
        assertThat(calls.mmis).isEmpty()
    }
}
