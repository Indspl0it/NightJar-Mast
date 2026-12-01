package dev.nightjar.mast.bridge.watchdog

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class BridgeSupervisorTest {

    /** Drives a supervisor with a manual clock and ticks every [WatchdogPolicy.TICK_MS]. */
    private class Driver(owner: RestartOwner, start: Long = 0L) {
        var now = start
        val supervisor = BridgeSupervisor(owner, start)
        val actions = mutableListOf<Pair<Long, WatchdogAction>>()

        fun record(list: List<WatchdogAction>) {
            list.forEach { actions += now to it }
        }

        /** Ticks until [until] (inclusive). */
        fun tickUntil(until: Long) {
            while (now < until) {
                now = minOf(now + WatchdogPolicy.TICK_MS, until)
                record(supervisor.tick(now))
            }
        }

        fun connect() = record(supervisor.onConnected(now))

        fun close() = record(supervisor.onSocketClosed(now))

        fun trigger() = record(supervisor.onTrigger(now))

        fun startResult(started: Boolean) = record(supervisor.onStartResult(started, now))

        val status: WatchdogStatus get() = supervisor.state.status

        fun lastAction(): WatchdogAction? = actions.lastOrNull { it.second != WatchdogAction.LoadCrashReport }?.second
    }

    @Test
    fun theStateIsUnknownBeforeTheFirstConnection() {
        val driver = Driver(RestartOwner.APP)
        assertNull(driver.supervisor.state.bridgeRunning)
        driver.connect()
        assertEquals(true, driver.supervisor.state.bridgeRunning)
        assertIs<WatchdogStatus.Running>(driver.status)
    }

    @Test
    fun aQuietRunningBridgeStaysRunningWithNoTimer() {
        val driver = Driver(RestartOwner.APP)
        driver.connect()
        assertNull(driver.supervisor.nextCheckAtMs())
        driver.tickUntil(3_600_000L)
        assertIs<WatchdogStatus.Running>(driver.status)
        assertTrue(driver.actions.isEmpty(), "${driver.actions}")
    }

    @Test
    fun aClosedSocketShowsDegradedAndStartsOneAttemptAtOnce() {
        val driver = Driver(RestartOwner.APP)
        driver.connect()
        driver.tickUntil(3_000L)
        driver.close()
        val status = assertIs<WatchdogStatus.Degraded>(driver.status)
        assertEquals(DownReason.SOCKET_CLOSED, status.reason)
        assertEquals(false, driver.supervisor.state.bridgeRunning)
        assertNull(status.nextAttemptAtMs)
        assertEquals(3_000L to WatchdogAction.StartBridge, driver.actions.first())
    }

    @Test
    fun aFailedAttemptWaitsForAnEventAndNoTimerRetries() {
        val driver = Driver(RestartOwner.APP)
        driver.connect()
        driver.close()
        driver.startResult(false)
        val status = assertIs<WatchdogStatus.Degraded>(driver.status)
        assertNull(status.nextAttemptAtMs)
        assertNull(driver.supervisor.nextCheckAtMs())

        val before = driver.actions.size
        driver.tickUntil(driver.now + 3_600_000L)
        assertEquals(before, driver.actions.size, "no timer starts the bridge again")

        driver.trigger()
        assertEquals(WatchdogAction.StartBridge, driver.lastAction())
    }

    @Test
    fun aTriggerDuringAnAttemptOrWhileRunningDoesNothing() {
        val driver = Driver(RestartOwner.APP)
        driver.connect()
        driver.trigger()
        assertTrue(driver.actions.isEmpty())

        driver.close()
        val before = driver.actions.size
        driver.trigger()
        assertEquals(before, driver.actions.size, "an attempt is running")
    }

    /** Lets the bridge come up and crash [count] times, about every [every] ms. */
    private fun crashes(driver: Driver, count: Int, every: Long) {
        repeat(count) {
            driver.connect()
            driver.tickUntil(driver.now + every)
            driver.close()
            if (driver.status is WatchdogStatus.Degraded) driver.startResult(true)
        }
    }

    @Test
    fun manyCrashesNeverStopTheRestarts() {
        val driver = Driver(RestartOwner.APP)
        crashes(driver, 20, every = 4_000L)
        assertIs<WatchdogStatus.Degraded>(driver.status)
        // Each crash gave one start. No count and no window stop them.
        assertEquals(20, driver.actions.count { it.second == WatchdogAction.StartBridge })
    }

    @Test
    fun theReportOfTheNewestCrashShowsAndAManualRestartStartsAtOnce() {
        val driver = Driver(RestartOwner.APP)
        crashes(driver, 2, every = 4_000L)
        // Each crash asked for the report once.
        assertEquals(2, driver.actions.count { it.second == WatchdogAction.LoadCrashReport })
        val report = CrashReport("panic-1000.txt", "thread main panicked")
        driver.supervisor.onCrashReport(report)
        assertEquals(report, assertIs<WatchdogStatus.Degraded>(driver.status).latestCrash)
        driver.startResult(false)
        assertEquals(report, assertIs<WatchdogStatus.Degraded>(driver.status).latestCrash)
        assertEquals(listOf(WatchdogAction.StartBridge), driver.supervisor.manualRestart(driver.now))
    }

    @Test
    fun aCrashOnlyAsksForAStartAReconnectOrAReportRead() {
        val driver = Driver(RestartOwner.APP)
        crashes(driver, 8, every = 2_000L)
        driver.supervisor.manualRestart(driver.now).forEach { driver.actions += driver.now to it }
        val allowed = setOf(WatchdogAction.StartBridge, WatchdogAction.Reconnect, WatchdogAction.LoadCrashReport)
        assertTrue(driver.actions.isNotEmpty())
        assertTrue(driver.actions.all { it.second in allowed }, "${driver.actions}")
    }

    @Test
    fun aStartWithoutAConnectionFailsTheAttemptAndWaitsForAnEvent() {
        val driver = Driver(RestartOwner.APP)
        driver.connect()
        driver.close()
        driver.startResult(true)
        assertEquals(WatchdogAction.Reconnect, driver.actions.last().second)
        val before = driver.actions.size
        driver.tickUntil(driver.now + WatchdogPolicy.CONNECT_WAIT_MS)
        val status = assertIs<WatchdogStatus.Degraded>(driver.status)
        assertNull(status.nextAttemptAtMs)
        assertEquals(before, driver.actions.size)
        assertNull(driver.supervisor.nextCheckAtMs())

        driver.trigger()
        assertEquals(WatchdogAction.StartBridge, driver.lastAction())
    }

    @Test
    fun withTheModuleSupervisorTheAppOnlyReconnects() {
        val driver = Driver(RestartOwner.MODULE)
        driver.connect()
        driver.close()
        assertEquals(WatchdogAction.Reconnect, driver.lastAction())
        // The reconnect gets no connection: the next one waits for an event.
        val before = driver.actions.size
        driver.tickUntil(driver.now + WatchdogPolicy.CONNECT_WAIT_MS)
        assertEquals(before, driver.actions.size)
        driver.trigger()
        assertEquals(before + 1, driver.actions.size)
        assertEquals(WatchdogAction.Reconnect, driver.lastAction())

        // Also after many crashes and after a manual restart.
        driver.tickUntil(driver.now + WatchdogPolicy.CONNECT_WAIT_MS)
        repeat(6) {
            driver.connect()
            driver.tickUntil(driver.now + 2_000L)
            driver.close()
            driver.tickUntil(driver.now + WatchdogPolicy.CONNECT_WAIT_MS)
        }
        assertIs<WatchdogStatus.Degraded>(driver.status)
        driver.trigger()
        assertEquals(WatchdogAction.Reconnect, driver.lastAction())
        driver.supervisor.manualRestart(driver.now).forEach { driver.actions += driver.now to it }
        assertTrue(driver.actions.none { it.second == WatchdogAction.StartBridge }, "${driver.actions}")
        assertTrue(driver.actions.any { it.second == WatchdogAction.Reconnect })
    }

    @Test
    fun theOwnerFollowsTheBootModule() {
        val d = Driver(RestartOwner.APP, start = 1_000L)
        d.connect()
        d.supervisor.setOwner(RestartOwner.MODULE)
        assertEquals(RestartOwner.MODULE, d.supervisor.owner)
        assertEquals(RestartOwner.MODULE, d.supervisor.state.owner)
        d.close()
        // With the module active, a crash gives a reconnect and never a start from the app.
        assertEquals(listOf(WatchdogAction.Reconnect), d.actions.map { it.second }.filter { it != WatchdogAction.LoadCrashReport })

        d.connect()
        d.supervisor.setOwner(RestartOwner.APP)
        d.close()
        assertEquals(WatchdogAction.StartBridge, d.lastAction())
    }

    @Test
    fun theNextCheckIsOnlyTheConnectDeadline() {
        val d = Driver(RestartOwner.APP, start = 1_000L)
        d.connect()
        // Healthy: no timer.
        assertNull(d.supervisor.nextCheckAtMs())

        d.close()
        assertIs<WatchdogStatus.Degraded>(d.status)
        // The attempt runs: its connect deadline is the only timer.
        assertEquals(d.now + WatchdogPolicy.CONNECT_WAIT_MS, d.supervisor.nextCheckAtMs())

        // After the connection the running bridge has no timer at all.
        d.startResult(true)
        d.connect()
        assertNull(d.supervisor.nextCheckAtMs())
    }
}
