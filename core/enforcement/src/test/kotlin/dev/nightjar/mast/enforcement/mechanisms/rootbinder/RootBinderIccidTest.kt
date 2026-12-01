package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderIccidTest {
    private class IccidCalls(var iccid: String?) : TelephonyCalls {
        val subscriptions = mutableMapOf(0 to 11)

        override fun subscriptionOf(slot: Int): Int? = subscriptions[slot]

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun iccId(subId: Int): String? = iccid
    }

    private fun answer(calls: IccidCalls, request: RootBinderRequest): WireResponse =
        RootBinderServer(calls, isRoot = { true }).answer(RootBinderCodec.wireOf(3L, request))

    @Test
    fun `the ICCID request travels on the wire and back`() {
        val request = RootBinderRequest.GetIccid(0)
        val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(9L, request))
        val wire = RootBinderWire.decodeRequest(bytes)

        assertThat(wire).isNotNull()
        assertThat(RootBinderCodec.requestOf(wire!!)).isEqualTo(request)
    }

    @Test
    fun `the helper answers with the ICCID digits as the payload`() {
        val response = answer(IccidCalls("8991000000000000001"), RootBinderRequest.GetIccid(0))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_OK)
        assertThat(response.boolValue).isTrue()
        assertThat(response.payload?.toString(Charsets.US_ASCII)).isEqualTo("8991000000000000001")
    }

    @Test
    fun `a slot with no ICCID gives a false answer and no payload`() {
        val response = answer(IccidCalls(null), RootBinderRequest.GetIccid(0))

        assertThat(response.boolValue).isFalse()
        assertThat(response.payload).isNull()
    }

    @Test
    fun `an empty slot gives no subscription`() {
        val response = answer(IccidCalls("8991000000000000001"), RootBinderRequest.GetIccid(1))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
    }

    @Test
    fun `the result text does not show the digits in a log`() {
        assertThat(RootBinderResult.Text("8991000000000000001").toString()).doesNotContain("8991")
    }
}
