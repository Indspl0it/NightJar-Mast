package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderRadioTest {
    /** The radio calls of the phone service, with one radio per subscription. */
    private class RadioCalls : TelephonyCalls {
        val subscriptions = mutableMapOf(0 to 11, 1 to 12)
        val radio = mutableMapOf(11 to true, 12 to true)
        val sets = mutableListOf<Pair<Int, Boolean>>()

        override fun subscriptionOf(slot: Int): Int? = subscriptions[slot]

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun isRadioOn(subId: Int): Boolean = radio[subId] ?: false

        override fun setRadio(subId: Int, on: Boolean): Boolean {
            sets += subId to on
            radio[subId] = on
            return true
        }
    }

    private val calls = RadioCalls()
    private val server = RootBinderServer(calls, isRoot = { true })

    private fun answer(request: RootBinderRequest): WireResponse = server.answer(RootBinderCodec.wireOf(3L, request))

    @Test
    fun `the radio requests travel on the wire and back`() {
        val requests = listOf(
            RootBinderRequest.GetRadioPower(1),
            RootBinderRequest.RadioPowerOn(1),
        )
        for (request in requests) {
            val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(9L, request))
            val wire = RootBinderWire.decodeRequest(bytes)
            assertThat(wire).isNotNull()
            assertThat(RootBinderCodec.requestOf(wire!!)).isEqualTo(request)
        }
    }

    @Test
    fun `a duration on any request makes it invalid`() {
        val wire = WireRequest(1L, RootBinderWire.OP_GET_RADIO, slot = 0, durationMs = 3_000L)

        assertThat(RootBinderCodec.requestOf(wire)).isNull()
        assertThat(RootBinderCodec.requestOf(WireRequest(1L, RootBinderWire.OP_RADIO_ON, slot = 0, durationMs = 3_000L))).isNull()
    }

    @Test
    fun `the removed power cycle code is not a request`() {
        val removedCycleOp = 6

        assertThat(RootBinderCodec.requestOf(WireRequest(1L, removedCycleOp, slot = 0, durationMs = 3_000L))).isNull()
        assertThat(RootBinderCodec.requestOf(WireRequest(1L, removedCycleOp, slot = 0))).isNull()
    }

    @Test
    fun `radio on never turns a radio off`() {
        calls.radio[12] = false

        val response = answer(RootBinderRequest.RadioPowerOn(1))

        assertThat(response.boolValue).isTrue()
        assertThat(calls.sets).containsExactly(12 to true)
        assertThat(answer(RootBinderRequest.RadioPowerOn(1)).boolValue).isTrue()
        assertThat(calls.sets).hasSize(1)
    }

    @Test
    fun `an empty slot gives no subscription and changes nothing`() {
        calls.subscriptions.remove(1)

        assertThat(answer(RootBinderRequest.RadioPowerOn(1)).status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
        assertThat(calls.sets).isEmpty()
    }
}
