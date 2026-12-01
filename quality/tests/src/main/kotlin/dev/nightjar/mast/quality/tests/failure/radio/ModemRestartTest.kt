package dev.nightjar.mast.quality.tests.failure.radio

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.QualityLog
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real modem restart on the lab device: the bridge sees the modem come back and re-applies the
 * DIAG log masks within 10 s of `running`, the bridge keeps running, and the allowed network types
 * do not change.
 *
 * How the restart is done: root writes `stop`, then `start`, to the `state` file of the one remote
 * processor named `modem` or `mpss`. `start` runs in a finally block, so the modem never stays
 * stopped. The debugfs crash path is never used.
 *
 * Calls come first. The test waits up to 2 minutes for the call state to become idle. It waits for
 * the call state event of the phone, not on a timer. It then checks once, before the stop, that no
 * call is active on any SIM and that the phone is outside emergency callback mode. When that never
 * holds, the test is skipped, never run. While the modem is stopped no call can be made, so the stop
 * lasts only until the state leaves `running`.
 *
 * What this test does not see, and where it is covered:
 * - A clean stop reports `offline`, not `crashed`, so the bridge writes no crash snapshot. The
 *   snapshot after a crash is covered by the bridge crash sink tests.
 * - The modem crash event on the app bus and the reconcile pass of every setting run in the app
 *   process. [ModemRestartSignalTest] covers them with the real trigger source and reconciler.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class ModemRestartTest {

    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    @Test
    fun aRealModemRestartReappliesTheMasksWithinTenSeconds() {
        val proc = ModemRestartShell.findModem()
        assumeTrue("No remote processor named modem or mpss on this device.", proc != null)
        checkNotNull(proc)
        assumeTrue("The modem is not running before the test.", ModemRestartShell.state(proc) == RUNNING)
        val bridgeBefore = RadioShell.bridgePid()
        val networkBefore = RadioShell.networkTypes()
        assumeTrue(
            "A call did not end in 2 minutes.",
            ModemRestartShell.awaitCallIdle(IDLE_WAIT_MS),
        )
        assumeTrue("A call or emergency callback mode is active just before the restart.", ModemRestartShell.callIdle())

        val sinceWall = System.currentTimeMillis()
        try {
            ModemRestartShell.stop(proc)
            assertNotNull(
                "The modem did not leave the running state.",
                RadioShell.awaitTrue(STOP_TIMEOUT_MS) { ModemRestartShell.state(proc) != RUNNING },
            )
        } finally {
            ModemRestartShell.start(proc)
        }
        var back = RadioShell.awaitTrue(START_TIMEOUT_MS) { ModemRestartShell.state(proc) == RUNNING }
        if (back == null) {
            // One more start, so a lost write never leaves the modem stopped.
            ModemRestartShell.start(proc)
            back = RadioShell.awaitTrue(START_TIMEOUT_MS) { ModemRestartShell.state(proc) == RUNNING }
        }
        assertNotNull("The modem is not running again. Check the lab device now.", back)
        val runningWall = System.currentTimeMillis()

        val reapplied = awaitLog(sinceWall, MASK_TIMEOUT_MS) { it.text.startsWith(MASK_LINE) }
        assertNotNull("The bridge did not report the masks after the restart.", reapplied)
        checkNotNull(reapplied)
        QualityLog.i(TAG, "Modem running at $runningWall, masks at ${reapplied.wallMs}: ${reapplied.text}")
        assertEquals("The mask re-apply failed: ${reapplied.text}", 'I', reapplied.level)
        assertTrue(
            "The masks came ${reapplied.wallMs - runningWall} ms after running, more than $MASK_LIMIT_MS ms.",
            reapplied.wallMs - runningWall <= MASK_LIMIT_MS,
        )

        assertEquals("The bridge restarted during the modem restart.", bridgeBefore, RadioShell.bridgePid())
        assertEquals("The allowed network types changed.", networkBefore, RadioShell.networkTypes())
    }

    private fun awaitLog(sinceWall: Long, timeoutMs: Long, pick: (ModemRestartShell.LogLine) -> Boolean): ModemRestartShell.LogLine? {
        var found: ModemRestartShell.LogLine? = null
        RadioShell.awaitTrue(timeoutMs) {
            found = ModemRestartShell.bridgeLog(sinceWall).firstOrNull(pick)
            found != null
        }
        return found
    }

    private companion object {
        const val TAG = "NjModemRestart"
        const val RUNNING = "running"
        const val MASK_LINE = "mask: after the modem restart:"
        const val IDLE_WAIT_MS = 120_000L
        const val STOP_TIMEOUT_MS = 30_000L
        const val START_TIMEOUT_MS = 60_000L
        const val MASK_TIMEOUT_MS = 30_000L
        const val MASK_LIMIT_MS = 10_000L
    }
}
