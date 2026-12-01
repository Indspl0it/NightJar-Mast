package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RootBinderGpsLockTest {
    private class LockCalls : TelephonyCalls {
        var lock: Int? = 1
        val overrides = mutableListOf<Pair<Int, Int>>()

        override fun subscriptionOf(slot: Int): Int? = if (slot == 0) 11 else null

        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L

        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true

        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false

        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true

        override fun gpsLock(subId: Int): Int? = lock

        override fun overrideGpsLock(subId: Int, value: Int) {
            overrides += subId to value
            lock = value
        }
    }

    private val calls = LockCalls()
    private val server = RootBinderServer(calls, isRoot = { true })

    @Test
    fun `the read gives the lock bits, and false without a value when the key is absent`() {
        val present = server.answer(RootBinderCodec.wireOf(1L, RootBinderRequest.GetGpsLock(0)))
        calls.lock = null
        val absent = server.answer(RootBinderCodec.wireOf(2L, RootBinderRequest.GetGpsLock(0)))

        assertThat(present.status).isEqualTo(RootBinderWire.STATUS_OK)
        assertThat(present.longValue).isEqualTo(1L)
        assertThat(present.boolValue).isTrue()
        assertThat(absent.status).isEqualTo(RootBinderWire.STATUS_OK)
        assertThat(absent.longValue).isNull()
        assertThat(absent.boolValue).isFalse()
    }

    @Test
    fun `a negative lock is a failed call`() {
        calls.lock = -3

        val response = server.answer(RootBinderCodec.wireOf(1L, RootBinderRequest.GetGpsLock(0)))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_API_THROWS)
    }

    @Test
    fun `the set overrides only the lock of the subscription of the slot`() {
        val response = server.answer(RootBinderCodec.wireOf(1L, RootBinderRequest.SetGpsLock(0, 3)))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_OK)
        assertThat(calls.overrides).containsExactly(11 to 3)
    }

    @Test
    fun `an empty slot changes nothing`() {
        val response = server.answer(RootBinderCodec.wireOf(1L, RootBinderRequest.SetGpsLock(1, 3)))

        assertThat(response.status).isEqualTo(RootBinderWire.STATUS_NO_SUBSCRIPTION)
        assertThat(calls.overrides).isEmpty()
    }

    @Test
    fun `both requests travel on the wire and back`() {
        for (request in listOf(RootBinderRequest.GetGpsLock(2), RootBinderRequest.SetGpsLock(1, 2))) {
            val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(5L, request))
            val wire = RootBinderWire.decodeRequest(bytes) ?: error("not decoded")
            assertThat(RootBinderCodec.requestOf(wire)).isEqualTo(request)
        }
    }

    @Test
    fun `a value out of range or extra fields are refused`() {
        val tooHigh = WireRequest(1L, RootBinderWire.OP_SET_GPS_LOCK, slot = 0, mask = 4L)
        val noValue = WireRequest(1L, RootBinderWire.OP_SET_GPS_LOCK, slot = 0)
        val withToggle = WireRequest(1L, RootBinderWire.OP_SET_GPS_LOCK, slot = 0, mask = 1L, toggle = 1)
        val readWithValue = WireRequest(1L, RootBinderWire.OP_GET_GPS_LOCK, slot = 0, mask = 1L)

        assertThat(RootBinderCodec.requestOf(tooHigh)).isNull()
        assertThat(RootBinderCodec.requestOf(noValue)).isNull()
        assertThat(RootBinderCodec.requestOf(withToggle)).isNull()
        assertThat(RootBinderCodec.requestOf(readWithValue)).isNull()
        assertThat(runCatching { RootBinderRequest.SetGpsLock(0, -1) }.isFailure).isTrue()
        assertThat(runCatching { RootBinderRequest.SetGpsLock(0, 4) }.isFailure).isTrue()
    }

    @Test
    fun `a helper without the carrier configuration methods answers api missing`() {
        val bare = object : TelephonyCalls {
            override fun subscriptionOf(slot: Int): Int? = 11
            override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0L
            override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true
            override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = false
            override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = true
        }
        val helper = RootBinderServer(bare, isRoot = { true })

        val read = helper.answer(RootBinderCodec.wireOf(1L, RootBinderRequest.GetGpsLock(0)))
        val set = helper.answer(RootBinderCodec.wireOf(2L, RootBinderRequest.SetGpsLock(0, 2)))

        assertThat(read.status).isEqualTo(RootBinderWire.STATUS_API_MISSING)
        assertThat(set.status).isEqualTo(RootBinderWire.STATUS_API_MISSING)
    }
}
