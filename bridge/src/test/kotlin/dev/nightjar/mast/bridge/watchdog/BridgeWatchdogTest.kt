package dev.nightjar.mast.bridge.watchdog

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.BridgeLauncher.ShellResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test

class BridgeWatchdogTest {

    /** Runs every submitted task at once on the calling thread. The timer is never started here. */
    private class InlineExecutor : ScheduledThreadPoolExecutor(1) {
        override fun execute(command: Runnable) {
            command.run()
        }
    }

    /** Records every call. It never touches a process or the radio. */
    private class FakeActions(var startWorks: Boolean = true) : WatchdogActions {
        val calls = mutableListOf<String>()
        var report: CrashReport? = CrashReport("panic-42.txt", "panicked at decode")

        override fun startBridge(): Boolean {
            calls += "start"
            return startWorks
        }

        override fun reconnect() {
            calls += "reconnect"
        }

        override fun latestCrash(): CrashReport? {
            calls += "report"
            return report
        }

        /** True when the refresh started a new bridge. */
        var refreshStarts = false

        override fun refreshModuleBridge(): Boolean {
            calls += "refresh"
            return refreshStarts
        }
    }

    private val executor = InlineExecutor()
    private var now = 0L
    private val states = mutableListOf<WatchdogState>()

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun watchdog(actions: WatchdogActions, owner: RestartOwner = RestartOwner.APP) =
        BridgeWatchdog(BridgeSupervisor(owner, now), actions, executor, { now }, { states += it })

    private fun BridgeWatchdog.advance(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += WatchdogPolicy.TICK_MS
            runTick()
        }
    }

    @Test
    fun aClosedSocketPublishesDegradedAndStartsTheBridgeAtOnce() {
        val actions = FakeActions()
        val watchdog = watchdog(actions)
        watchdog.onConnected()
        assertEquals(true, states.last().bridgeRunning)
        watchdog.onSocketClosed()
        assertEquals(false, states.last().bridgeRunning)
        assertIs<WatchdogStatus.Degraded>(states.last().status)
        // The start answers at once, so the client reconnects before the report is read.
        assertEquals(listOf("start", "reconnect", "report"), actions.calls)
        watchdog.onConnected()
        assertIs<WatchdogStatus.Running>(watchdog.state.status)
    }

    @Test
    fun startRunsTheLauncherOnceEvenWhenItFails() {
        val actions = FakeActions(startWorks = false)
        val watchdog = watchdog(actions)
        watchdog.start()
        assertEquals(listOf("start"), actions.calls)
        // The failed first attempt is not dropped and no timer step starts it again.
        watchdog.advance(3_600_000L)
        assertEquals(listOf("start"), actions.calls)
        assertIs<WatchdogStatus.Degraded>(watchdog.state.status)
        watchdog.onTrigger()
        assertEquals(listOf("start", "start"), actions.calls)
    }

    private fun gatedWatchdog(
        actions: WatchdogActions,
        gate: BridgeStartGate,
        owner: RestartOwner = RestartOwner.MODULE,
    ) =
        BridgeWatchdog(BridgeSupervisor(owner, now), actions, executor, { now }, { states += it }, gate)

    @Test
    fun withAChangedBinaryNoClientConnectsBeforeTheSwapIsDone() {
        val events = mutableListOf<String>()
        val actions = object : WatchdogActions {
            override fun startBridge(): Boolean = true
            override fun reconnect() {
                events += "reconnect"
            }
            override fun latestCrash(): CrashReport? = null
            override fun refreshModuleBridge(): Boolean {
                events += "stop old bridge"
                events += "start new bridge"
                return true
            }
        }
        val gate = BridgeStartGate()
        val watchdog = gatedWatchdog(actions, gate)
        // The client's first connection waits on the gate and asks for the check.
        gate.whenOpen { events += "client connects" }
        assertTrue(events.isEmpty(), "nothing connects before the check")
        watchdog.checkBeforeConnect()

        // The old code connected first and swapped the bridge under the open session.
        assertEquals(listOf("stop old bridge", "start new bridge", "client connects", "reconnect"), events)
        watchdog.checkBeforeConnect()
        watchdog.start()
        watchdog.setRestartOwner(RestartOwner.APP)
        assertEquals(1, events.count { it == "stop old bridge" }, "one check per app process")
    }

    @Test
    fun theGateStaysClosedWhileTheSwapRunsOnTheWatchdogThread() {
        val swapping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val actions = object : WatchdogActions {
            override fun startBridge(): Boolean = true
            override fun reconnect() = Unit
            override fun latestCrash(): CrashReport? = null
            override fun refreshModuleBridge(): Boolean {
                swapping.countDown()
                release.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        val thread = Executors.newSingleThreadScheduledExecutor()
        try {
            val gate = BridgeStartGate()
            val connected = CountDownLatch(1)
            val watchdog = BridgeWatchdog(
                BridgeSupervisor(RestartOwner.APP, now), actions, thread, { now }, { states += it }, gate,
            )
            gate.whenOpen { connected.countDown() }
            watchdog.checkBeforeConnect()

            assertTrue(swapping.await(5, TimeUnit.SECONDS))
            assertTrue(!gate.isOpen && connected.count == 1L, "no connection while the old bridge is replaced")
            release.countDown()
            assertTrue(connected.await(5, TimeUnit.SECONDS), "the client connects once the swap is done")
        } finally {
            thread.shutdownNow()
        }
    }

    @Test
    fun aCheckThatFailsOrThrowsStillOpensTheGate() {
        val failing = object : WatchdogActions {
            override fun startBridge(): Boolean = true
            override fun reconnect() = Unit
            override fun latestCrash(): CrashReport? = null
            override fun refreshModuleBridge(): Boolean = error("root shell failed")
        }
        val gate = BridgeStartGate()
        gatedWatchdog(failing, gate, RestartOwner.APP).checkBeforeConnect()
        assertTrue(gate.isOpen)

        val stoppedGate = BridgeStartGate()
        val stopped = ScheduledThreadPoolExecutor(1).apply { shutdownNow() }
        BridgeWatchdog(BridgeSupervisor(RestartOwner.APP, now), FakeActions(), stopped, { now }, { }, stoppedGate)
            .checkBeforeConnect()
        assertTrue(stoppedGate.isOpen, "a shut-down watchdog never holds the client")
    }

    @Test
    fun startAloneRunsNoCheckAndAnUnusedGateKeepsTheOldOrder() {
        val actions = FakeActions()
        watchdog(actions, RestartOwner.MODULE).start()
        assertEquals(listOf("reconnect"), actions.calls)
        val open = BridgeStartGate.opened()
        var ran = 0
        open.whenOpen { ran++ }
        val cancel = BridgeStartGate().whenOpen { ran += 10 }
        cancel()
        assertEquals(1, ran)
    }

    @Test
    fun aSecondStartDoesNothing() {
        val actions = FakeActions()
        val watchdog = watchdog(actions)
        watchdog.start()
        watchdog.start()
        assertEquals(listOf("start", "reconnect"), actions.calls)
    }

    @Test
    fun aFailedStartWaitsForAnEventAndNoTimerRetries() {
        val actions = FakeActions(startWorks = false)
        val watchdog = watchdog(actions)
        watchdog.onConnected()
        watchdog.onSocketClosed()
        // The crash gives one start, then the report is read.
        assertEquals(listOf("start", "report"), actions.calls)
        watchdog.advance(3_600_000L)
        assertEquals(listOf("start", "report"), actions.calls)
        watchdog.onTrigger()
        assertEquals(listOf("start", "start"), actions.calls.filter { it != "report" })
    }

    @Test
    fun aStartThatThrowsCountsAsAFailedStart() {
        val actions = object : WatchdogActions {
            var starts = 0
            override fun startBridge(): Boolean {
                starts++
                error("root shell gone")
            }
            override fun reconnect() = Unit
            override fun latestCrash(): CrashReport? = null
        }
        val watchdog = watchdog(actions)
        watchdog.onConnected()
        watchdog.onSocketClosed()
        assertEquals(1, actions.starts)
        val status = assertIs<WatchdogStatus.Degraded>(watchdog.state.status)
        assertNull(status.nextAttemptAtMs)
    }

    @Test
    fun aCrashReadsTheReportAndManyCrashesNeverStopTheRestarts() {
        val actions = FakeActions()
        val watchdog = watchdog(actions)
        repeat(6) {
            watchdog.onConnected()
            watchdog.advance(2_000L)
            watchdog.onSocketClosed()
        }
        val status = assertIs<WatchdogStatus.Degraded>(watchdog.state.status)
        assertEquals(CrashReport("panic-42.txt", "panicked at decode"), status.latestCrash)
        assertEquals(6, actions.calls.count { it == "start" })
        val calls = actions.calls.size
        watchdog.advance(3_600_000L)
        assertEquals(calls, actions.calls.size)
        watchdog.manualRestart()
        // The start works, so the client reconnects after it.
        assertEquals(listOf("start", "reconnect"), actions.calls.drop(calls).filter { it != "report" })
    }

    @Test
    fun withTheModuleSupervisorTheWatchdogNeverStartsTheBridge() {
        val actions = FakeActions()
        val watchdog = watchdog(actions, RestartOwner.MODULE)
        repeat(8) {
            watchdog.onConnected()
            watchdog.advance(2_000L)
            watchdog.onSocketClosed()
            watchdog.advance(WatchdogPolicy.CONNECT_WAIT_MS)
            watchdog.onTrigger()
        }
        watchdog.manualRestart()
        assertTrue("start" !in actions.calls, "${actions.calls}")
        assertTrue("reconnect" in actions.calls)
    }

    @Test
    fun theListenerGetsEachStateOnce() {
        val watchdog = watchdog(FakeActions())
        watchdog.onConnected()
        watchdog.onConnected()
        assertEquals(1, states.size)
    }

    @Test
    fun launcherActionsReportOnlyARunningBridgeAsStarted() {
        // A launcher on a build without the binary gives NotBuilt: the start failed.
        val shell = object : BridgeLauncher.RootShell {
            override fun run(script: String, timeoutMs: Long) = ShellResult(1, "")
        }
        val launcher = BridgeLauncher(
            shell = shell,
            nativeLibraryDir = java.io.File("."),
            expectedSha256 = "",
            appUid = 10_123,
            probe = { false },
            stopper = { false },
        )
        var connects = 0
        val actions = LauncherActions(launcher, CrashReports { null }) { connects++ }
        assertEquals(false, actions.startBridge())
        actions.reconnect()
        assertEquals(1, connects)
        assertNull(actions.latestCrash())
    }

    @Test
    fun crashReportsReadOnlyAPanicFile() {
        val scripts = mutableListOf<String>()
        val shell = object : BridgeLauncher.RootShell {
            override fun run(script: String, timeoutMs: Long): ShellResult {
                scripts += script
                return when {
                    script == RootCrashReports.SCRIPT_LIST ->
                        ShellResult(0, "1700000000000.njr\npanic-1700000000001-1.txt\npanic-1.txt\n")
                    script.startsWith("head -c") -> ShellResult(0, "thread 'decode' panicked")
                    else -> ShellResult(1, "")
                }
            }
        }
        val report = RootCrashReports(shell).latest()
        assertEquals(CrashReport("panic-1700000000001-1.txt", "thread 'decode' panicked"), report)
        assertEquals(
            "head -c ${RootCrashReports.MAX_TEXT_CHARS} ${RootCrashReports.CRASH_DIR}/panic-1700000000001-1.txt\n",
            scripts.last(),
        )
        assertNull(RootCrashReports.newestName("x.txt\n../panic-1.txt\npanic-1.txt;rm\n"))
        assertFailsWith<IllegalArgumentException> { RootCrashReports.readScript("panic-1.txt; id") }
        val empty = object : BridgeLauncher.RootShell {
            override fun run(script: String, timeoutMs: Long) = ShellResult(0, "")
        }
        assertNull(RootCrashReports(empty).latest())
    }
}
