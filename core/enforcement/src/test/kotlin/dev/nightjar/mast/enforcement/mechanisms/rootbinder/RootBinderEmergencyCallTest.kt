package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderEmergencyCallTest {
    private class EmergencyCalls(var emergency: Boolean) : TelephonyCalls {
        var asked = 0

        override fun subscriptionOf(slot: Int): Int? = null

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun isInEmergencyCall(): Boolean {
            asked += 1
            return emergency
        }
    }

    private val calls = EmergencyCalls(true)
    private val server = RootBinderServer(calls, isRoot = { true })

    @Test
    fun `the helper answers what the telecom service says`() {
        val yes = server.answer(RootBinderCodec.wireOf(3L, RootBinderRequest.GetEmergencyCall))
        calls.emergency = false
        val no = server.answer(RootBinderCodec.wireOf(4L, RootBinderRequest.GetEmergencyCall))

        assertThat(yes.boolValue).isTrue()
        assertThat(no.boolValue).isFalse()
        assertThat(calls.asked).isEqualTo(2)
    }

    @Test
    fun `the request travels on the wire and back`() {
        val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(7L, RootBinderRequest.GetEmergencyCall))
        val wire = RootBinderWire.decodeRequest(bytes)

        assertThat(RootBinderCodec.requestOf(wire!!)).isEqualTo(RootBinderRequest.GetEmergencyCall)
    }

    @Test
    fun `a request with a slot is not the emergency read`() {
        val wire = WireRequest(5L, RootBinderWire.OP_GET_EMERGENCY_CALL, slot = 0)

        assertThat(RootBinderCodec.requestOf(wire)).isNull()
    }

    @Test
    fun `a helper without the method answers api missing`() {
        val bare = object : TelephonyCalls {
            override fun subscriptionOf(slot: Int): Int? = 12
            override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L
            override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true
            override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false
            override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true
        }
        val response = RootBinderServer(bare, isRoot = { true })
            .answer(RootBinderCodec.wireOf(3L, RootBinderRequest.GetEmergencyCall))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_API_MISSING)
    }
}
