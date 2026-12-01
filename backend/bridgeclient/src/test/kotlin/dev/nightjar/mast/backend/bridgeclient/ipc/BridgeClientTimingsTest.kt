package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class BridgeClientTimingsTest {

    @Test
    fun defaultsHaveOnlyHandshakeWriteAndCommandLimits() {
        val timings = BridgeClientTimings()
        assertThat(timings.handshakeTimeoutMs).isEqualTo(5_000L)
        assertThat(timings.writeTimeoutMs).isEqualTo(5_000L)
        assertThat(timings.defaultCommandTimeoutMs).isEqualTo(5_000L)
    }

    @Test
    fun limitsThatAreNotPositiveAreRefused() {
        assertFailsWith<IllegalArgumentException> { BridgeClientTimings(handshakeTimeoutMs = 0L) }
        assertFailsWith<IllegalArgumentException> { BridgeClientTimings(writeTimeoutMs = 0L) }
        assertFailsWith<IllegalArgumentException> { BridgeClientTimings(defaultCommandTimeoutMs = 0L) }
    }
}
