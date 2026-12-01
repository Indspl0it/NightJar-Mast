package dev.nightjar.mast.app.wiring.monitoring

import app.cash.turbine.test
import dev.nightjar.mast.hook.host.HookProcessInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HookBindWakesTest {

    private fun process(session: Long, name: String = "com.android.phone") =
        HookProcessInfo(1001, name, name, listOf("esim_confirm"), 0, 0, 0, 0, sessionId = session)

    @Test
    fun aNewHookedProcessWakesTheMonitoringServiceAndALeaveDoesNot() = runTest {
        val processes = MutableStateFlow(listOf(process(1)))
        hookBinds(processes).test {
            // The links that were there at the start give no wake.
            expectNoEvents()

            processes.value = listOf(process(1), process(2, "com.oplus.radio"))
            awaitItem()

            processes.value = listOf(process(2, "com.oplus.radio"))
            expectNoEvents()

            // The phone process restarts: a new session of the same process is a new bind.
            processes.value = listOf(process(2, "com.oplus.radio"), process(3))
            awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aStartWithNoLinkWakesAtTheFirstBind() = runTest {
        val processes = MutableStateFlow(emptyList<HookProcessInfo>())
        hookBinds(processes).test {
            expectNoEvents()
            processes.value = listOf(process(7))
            awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
