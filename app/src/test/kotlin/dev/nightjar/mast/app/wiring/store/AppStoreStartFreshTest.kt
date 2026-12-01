package dev.nightjar.mast.app.wiring.store

import dev.nightjar.mast.store.wipe.WipeResult
import dev.nightjar.mast.store.wipe.WipeScope
import dev.nightjar.mast.ui.health.state.storekey.StartFreshOutcome
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

class AppStoreStartFreshTest {

    private var relaunches = 0

    private fun startFresh(result: () -> WipeResult) =
        AppStoreStartFresh(flowOf(true), { result() }, { relaunches++ })

    @Test
    fun aCompleteRemovalRelaunchesTheApp() = runTest {
        val outcome = startFresh { WipeResult.RemovedAll(keysDestroyed = true, leftoverFiles = 0, resumed = false) }.startFresh()

        assertEquals(StartFreshOutcome.RESTARTING, outcome)
        assertEquals(1, relaunches)
    }

    @Test
    fun aRemovalWithLeftoversStillRelaunches() = runTest {
        // The database is closed and the keys are gone: this process cannot go on in any case.
        val outcome = startFresh { WipeResult.RemovedAll(keysDestroyed = false, leftoverFiles = 2, resumed = false) }.startFresh()

        assertEquals(StartFreshOutcome.RESTARTING, outcome)
        assertEquals(1, relaunches)
    }

    @Test
    fun everyOtherResultKeepsTheProcess() = runTest {
        val cases = mapOf(
            WipeResult.NotAuthorized to StartFreshOutcome.NOT_AUTHORIZED,
            WipeResult.KeyNotLost to StartFreshOutcome.NOT_NEEDED,
            WipeResult.AlreadyRunning to StartFreshOutcome.BUSY,
            WipeResult.Failed("the store failed", resumable = false) to StartFreshOutcome.FAILED,
            WipeResult.EnforcementActive to StartFreshOutcome.FAILED,
            WipeResult.Done(WipeScope.AllHistory, 0, 0, null, vacuumed = false, resumed = false) to StartFreshOutcome.FAILED,
        )
        for ((result, expected) in cases) {
            assertEquals(expected, startFresh { result }.startFresh(), "Result $result")
        }
        assertEquals(0, relaunches)
    }

    @Test
    fun aThrowingWipeIsAFailureAndKeepsTheProcess() = runTest {
        val outcome = startFresh { throw IllegalStateException("disk") }.startFresh()

        assertEquals(StartFreshOutcome.FAILED, outcome)
        assertEquals(0, relaunches)
    }
}
