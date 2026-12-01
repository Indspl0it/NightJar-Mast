package dev.nightjar.mast.app.wiring.bringup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BlockingBridgeWaitTest {
    @Test
    fun `returns true when the bridge is already up`() {
        val wait = BlockingBridgeWait(flowOf(true), { it }, { false }, failLoudly = true)
        assertTrue(wait.await(1_000))
    }

    @Test
    fun `returns false when the time ends before the bridge is up`() {
        val wait = BlockingBridgeWait(MutableStateFlow(false), { it }, { false }, failLoudly = true)
        assertFalse(wait.await(20))
    }

    @Test
    fun `fails loudly on the main thread in a debug build`() {
        val wait = BlockingBridgeWait(flowOf(true), { it }, { true }, failLoudly = true)
        try {
            wait.await(1_000)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("The bridge wait must not run on the main thread.", e.message)
        }
    }

    @Test
    fun `does not wait on the main thread in a release build`() {
        val wait = BlockingBridgeWait(flowOf(true), { it }, { true }, failLoudly = false)
        assertFalse(wait.await(1_000))
    }
}
