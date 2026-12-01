package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderCarrierPrivilegeTest {
    private class PrivilegeCalls : TelephonyCalls {
        val checks = mutableListOf<Pair<Int, String>>()
        var status = 1

        override fun subscriptionOf(slot: Int): Int? = if (slot == 1) 12 else null

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun carrierPrivilegeStatus(subId: Int, packageName: String): Int {
            checks += subId to packageName
            return status
        }
    }

    private val calls = PrivilegeCalls()
    private val server = RootBinderServer(calls, isRoot = { true })
    private val request = RootBinderRequest.CheckCarrierPrivilege(1, "com.example.carrier")

    @Test
    fun `the check reads the status of the package on the subscription of the slot`() {
        val response = server.answer(RootBinderCodec.wireOf(3L, request))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_OK)
        assertThat(response.boolValue).isTrue()
        assertThat(calls.checks).containsExactly(12 to "com.example.carrier")
    }

    @Test
    fun `any status other than has access reads as no privilege`() {
        for (status in listOf(0, -1, -2, 2)) {
            calls.status = status
            assertThat(server.answer(RootBinderCodec.wireOf(3L, request)).boolValue).isFalse()
        }
    }

    @Test
    fun `the request travels on the wire and back`() {
        val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(7L, request))
        val wire = RootBinderWire.decodeRequest(bytes)

        assertThat(wire?.packageName).isEqualTo("com.example.carrier")
        assertThat(RootBinderCodec.requestOf(wire!!)).isEqualTo(request)
    }

    @Test
    fun `an empty slot reads nothing`() {
        val response = server.answer(RootBinderCodec.wireOf(3L, RootBinderRequest.CheckCarrierPrivilege(0, "com.example.carrier")))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
        assertThat(calls.checks).isEmpty()
    }

    @Test
    fun `a package name on another call or a bad name is refused`() {
        val onOtherCall = WireRequest(1L, RootBinderWire.OP_GET_RADIO, slot = 0, packageName = "com.example.carrier")
        val noName = WireRequest(1L, RootBinderWire.OP_CARRIER_PRIVILEGE, slot = 0)
        val withToggle = WireRequest(1L, RootBinderWire.OP_CARRIER_PRIVILEGE, slot = 0, toggle = 1, packageName = "a.b")

        assertThat(RootBinderCodec.requestOf(onOtherCall)).isNull()
        assertThat(RootBinderCodec.requestOf(noName)).isNull()
        assertThat(RootBinderCodec.requestOf(withToggle)).isNull()
        assertThat(runCatching { RootBinderRequest.CheckCarrierPrivilege(0, "nodot") }.isFailure).isTrue()
        assertThat(runCatching { RootBinderRequest.CheckCarrierPrivilege(0, "a.b; rm") }.isFailure).isTrue()
        assertThat(runCatching { RootBinderRequest.CheckCarrierPrivilege(0, "a." + "b".repeat(200)) }.isFailure).isTrue()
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
        val response = RootBinderServer(bare, isRoot = { true }).answer(RootBinderCodec.wireOf(3L, request))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_API_MISSING)
    }
}
