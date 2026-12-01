package dev.nightjar.mast.quality.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import java.lang.reflect.Proxy

class ControlSurfaceTest {

    // Callers.

    @Test
    fun onlyRootAndShellMayCall() {
        assertThat(ControlCommands.isAllowedCaller(0)).isTrue()
        assertThat(ControlCommands.isAllowedCaller(2000)).isTrue()
        for (uid in listOf(1000, 1001, 10123, 2001, -1)) {
            assertThat(ControlCommands.isAllowedCaller(uid)).isFalse()
        }
    }

    // JSON and masking.

    @Test
    fun jsonEscapesAndMasksLongDigitRuns() {
        val json = ControlJson.obj(
            "imsi" to "IMSI 001010000000001",
            "text" to "a\"b\\c\nd\u0001",
            "n" to 12345678901L,
            "list" to listOf(true, null, 1.5, Double.NaN),
        )
        assertThat(json).isEqualTo(
            "{\"imsi\":\"IMSI ***...0001\",\"text\":\"a\\\"b\\\\c\\nd\\u0001\",\"n\":12345678901," +
                "\"list\":[true,null,1.5,null]}",
        )
        assertThat(ControlJson.mask("cell 12345 id 001010000001234")).isEqualTo("cell 12345 id ***...1234")
    }

    @Test
    fun errorJsonSaysNotOk() {
        assertThat(ControlCommands.errorJson("No.")).isEqualTo("{\"ok\":false,\"error\":\"No.\"}")
    }

    // Dump.

    @Test
    fun dumpReportsAbsentServicesAsNotBound() {
        val json = ControlDump.build(notifierBound = false, bus = null, bridge = null, elapsedRealtimeMs = 42L)
        assertThat(json).contains("\"ok\":true")
        assertThat(json).contains("\"elapsedRealtimeMs\":42")
        assertThat(json).contains("\"notifier\":{\"bound\":false}")
        assertThat(json).contains("\"bus\":{\"bound\":false}")
        assertThat(json).contains("\"bridge\":{\"bound\":false}")
    }

    @Test
    fun dumpReadsBoundServicesAndReportsAReadThatThrows() {
        val bus = proxy<EventBus> { name -> if (name == "getStats") MutableStateFlow(STATS) else null }
        val json = ControlDump.build(true, bus, null, 1L)
        assertThat(json).contains("\"bus\":{\"bound\":true,\"published\":7,\"dropped\":0,\"reorderWindowMs\":250,")
        val broken = proxy<EventBus> { error("bus failed") }
        val brokenJson = ControlDump.build(true, broken, null, 1L)
        assertThat(brokenJson).contains("\"bus\":{\"bound\":true,\"error\":\"IllegalStateException\"}")
    }

    private companion object {
        val STATS = BusStats(published = 7, dropped = 0, reorderWindowMs = 250, lagMs = 3)

        // A dynamic proxy, so the test does not depend on every member of a frozen interface.
        inline fun <reified T> proxy(crossinline answer: (String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                answer(method.name)
            } as T
    }
}
