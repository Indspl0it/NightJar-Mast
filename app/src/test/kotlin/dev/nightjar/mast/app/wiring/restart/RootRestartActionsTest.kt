package dev.nightjar.mast.app.wiring.restart

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootRestartActionsTest {

    /** A shell that answers each script with the next queued result and keeps the scripts. */
    private class TestShell(vararg results: BridgeLauncher.ShellResult) : BridgeLauncher.RootShell {
        private val queue = ArrayDeque(results.toList())
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return queue.removeFirstOrNull() ?: BridgeLauncher.ShellResult(-1, "")
        }
    }

    private fun ok(out: String) = BridgeLauncher.ShellResult(0, out)

    private val listing = "remoteproc0 adsp\nremoteproc1 cdsp\nremoteproc2 modem\n"

    @Test
    fun `modem restart writes stop and start to the modem processor and reports done`() = runTest {
        val shell = TestShell(ok(listing), ok("started\n"), ok("running\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.DONE)
        assertThat(shell.scripts).hasSize(3)
        assertThat(shell.scripts[0]).isEqualTo(RootRestartActions.LIST_SCRIPT)
        val start = shell.scripts[1]
        assertThat(start).contains("echo stop > /sys/class/remoteproc/remoteproc2/state")
        assertThat(start).contains("echo start > /sys/class/remoteproc/remoteproc2/state")
        assertThat(start).contains("setsid sh -c")
        assertThat(start).doesNotContain("debugfs")
        assertThat(shell.scripts[2]).isEqualTo(RootRestartActions.POLL_SCRIPT)
    }

    @Test
    fun `a modem that is not running after the restart is a failure`() = runTest {
        val shell = TestShell(ok(listing), ok("started\n"), ok("offline\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.FAILED)
    }

    @Test
    fun `a poll that ends while the restart still runs is a failure`() = runTest {
        val shell = TestShell(ok(listing), ok("started\n"), ok("restarting\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.FAILED)
    }

    @Test
    fun `a start script that did not start the separate process touches nothing more`() = runTest {
        val shell = TestShell(ok(listing), BridgeLauncher.ShellResult(7, ""))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.FAILED)
        assertThat(shell.scripts).hasSize(2)
    }

    @Test
    fun `no root gives no root and runs no restart`() = runTest {
        val shell = TestShell(BridgeLauncher.ShellResult(-1, ""))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.NO_ROOT)
        assertThat(shell.scripts).hasSize(1)
    }

    @Test
    fun `a call that is active gives call active and runs no script`() = runTest {
        val shell = TestShell(ok(listing))
        val calls = FakeCallContext(CallActivity.CALL)
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler), calls = calls)

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.CALL_ACTIVE)
        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.CALL_ACTIVE)
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `a phone without a modem processor gives not found`() = runTest {
        val shell = TestShell(ok("remoteproc0 adsp\nremoteproc1 cdsp\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.NOT_FOUND)
        assertThat(shell.scripts).hasSize(1)
    }

    @Test
    fun `the modem processor names come from the device profile`() {
        // The processors of a phone whose modem processor is named after its "mss" subsystem.
        val phone = "remoteproc0 3000000.remoteproc-adsp\nremoteproc1 32300000.remoteproc-cdsp\n" +
            "remoteproc2 4080000.remoteproc-mss\nremoteproc3 soccp\n"
        assertThat(RootRestartActions.modemProcessor(phone, setOf("mss", "modem", "mpss"))).isEqualTo("remoteproc2")
        // Names from a profile that does not list the subsystem find nothing.
        assertThat(RootRestartActions.modemProcessor(phone, setOf("modem"))).isNull()
        // No names in the profile: the built-in names apply, and they hold "mss".
        assertThat(RootRestartActions.namesOrDefault(emptySet())).isEqualTo(RootRestartActions.MODEM_NAMES)
        assertThat(RootRestartActions.namesOrDefault(setOf(" MSS ", ""))).containsExactly("mss")
        assertThat(RootRestartActions.modemProcessor(phone, RootRestartActions.namesOrDefault(emptySet())))
            .isEqualTo("remoteproc2")
    }

    @Test
    fun `the modem processor is found by its exact name first, then by a single partial name`() {
        assertThat(RootRestartActions.modemProcessor(listing)).isEqualTo("remoteproc2")
        assertThat(RootRestartActions.modemProcessor("remoteproc0 adsp\nremoteproc3 MPSS\n")).isEqualTo("remoteproc3")
        assertThat(RootRestartActions.modemProcessor("remoteproc0 adsp\nremoteproc4 4080000.remoteproc-mpss\n"))
            .isEqualTo("remoteproc4")
        // Two partial matches: not sure which one is the modem.
        assertThat(RootRestartActions.modemProcessor("remoteproc1 mpss-a-x\nremoteproc2 modem-b\n")).isNull()
        // Two exact matches: not sure either.
        assertThat(RootRestartActions.modemProcessor("remoteproc1 modem\nremoteproc2 mpss\n")).isNull()
        // Lines that are not "folder name", and folder names that are not remote processors, count for nothing.
        assertThat(RootRestartActions.modemProcessor("garbage\n../etc modem\nremoteproc1234 modem\n\n")).isNull()
        assertThat(RootRestartActions.modemProcessor("")).isNull()
    }

    @Test
    fun `the modem processor is found by its firmware or device name when its own name does not say modem`() {
        val names = setOf("mss", "modem", "mpss")
        // The own names say nothing; the firmware file of one processor is "modem".
        val byFirmware = "remoteproc0 adsp\nremoteproc0 @firmware adsp\nremoteproc1 cdsp\n" +
            "remoteproc2 q6-proc\nremoteproc2 @firmware modem\nremoteproc2 @device 4080000.remoteproc\n"
        assertThat(RootRestartActions.modemProcessor(byFirmware, names)).isEqualTo("remoteproc2")
        // The device folder name holds the subsystem.
        val byDevice = "remoteproc0 adsp\nremoteproc1 proc\nremoteproc1 @device 4080000.remoteproc-mss\n"
        assertThat(RootRestartActions.modemProcessor(byDevice, names)).isEqualTo("remoteproc1")
        // A processor that has no name line at all can still be found by its firmware.
        assertThat(RootRestartActions.modemProcessor("remoteproc3 @firmware mpss\n", names)).isEqualTo("remoteproc3")
        // An own name wins over a firmware name of another processor.
        val own = "remoteproc0 modem\nremoteproc1 other\nremoteproc1 @firmware modem\n"
        assertThat(RootRestartActions.modemProcessor(own, names)).isEqualTo("remoteproc0")
        // Two processors with the same firmware name: not sure which one is the modem.
        val twice = "remoteproc0 a\nremoteproc0 @firmware modem\nremoteproc1 b\nremoteproc1 @firmware modem\n"
        assertThat(RootRestartActions.modemProcessor(twice, names)).isNull()
        // Unknown attribute kinds and folders that are not remote processors count for nothing.
        assertThat(RootRestartActions.modemProcessor("remoteproc0 @other modem\n../x @firmware modem\n", names)).isNull()
    }

    @Test
    fun `the list script reads the state file, the name, the firmware and the device of each processor`() {
        val script = RootRestartActions.LIST_SCRIPT
        assertThat(script).contains("/sys/class/remoteproc/remoteproc*")
        assertThat(script).contains("/state")
        assertThat(script).contains("/name")
        assertThat(script).contains("/firmware")
        assertThat(script).contains("readlink")
        assertThat(script).endsWith("exit 0\n")
    }

    @Test
    fun `the start script refuses a folder that is not a remote processor`() {
        val refused = runCatching { RootRestartActions.modemStartScript("remoteproc1; reboot") }
        assertThat(refused.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `phone process restart reports done when a new process runs`() = runTest {
        val shell = TestShell(ok("restarted\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.DONE)
        assertThat(shell.scripts.single()).isEqualTo(RootRestartActions.PHONE_SCRIPT)
        assertThat(shell.scripts.single()).contains("pidof com.android.phone")
    }

    @Test
    fun `phone process restart maps each script mark`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cases = listOf(
            BridgeLauncher.ShellResult(3, "none\n") to RestartOutcome.NOT_FOUND,
            BridgeLauncher.ShellResult(4, "kill_failed\n") to RestartOutcome.FAILED,
            BridgeLauncher.ShellResult(5, "waiting\n") to RestartOutcome.FAILED,
            BridgeLauncher.ShellResult(1, "") to RestartOutcome.NO_ROOT,
            BridgeLauncher.ShellResult(-1, "") to RestartOutcome.NO_ROOT,
        )
        for ((result, expected) in cases) {
            val actions = RootRestartActions(TestShell(result), dispatcher)
            assertThat(actions.restartPhoneProcess()).isEqualTo(expected)
        }
    }

    @Test
    fun `a restart runs at once with no wait for a call`() = runTest {
        val shell = TestShell(ok("restarted\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.DONE)
        assertThat(shell.scripts).hasSize(1)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a second restart while one runs returns already running`() = runTest(UnconfinedTestDispatcher()) {
        val shell = TestShell(ok("restarted\n"))
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        val first = async { actions.restartPhoneProcess() }
        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.ALREADY_RUNNING)

        assertThat(first.await()).isEqualTo(RestartOutcome.DONE)
        assertThat(shell.scripts).hasSize(1)
    }

    @Test
    fun `a shell that throws is a failure, never done`() = runTest {
        val shell = object : BridgeLauncher.RootShell {
            override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult =
                throw IllegalStateException("synthetic shell failure")
        }
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler))

        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.FAILED)
    }

    /** Keeps the markers and the scripts in one list, in the order they came. */
    private class Timeline {
        val entries = mutableListOf<String>()
        val markers = RestartMarkers { action, txn, outcome -> entries += "mark $action $txn ${outcome ?: "start"}" }

        fun shell(vararg results: BridgeLauncher.ShellResult): BridgeLauncher.RootShell = object : BridgeLauncher.RootShell {
            private val queue = ArrayDeque(results.toList())

            override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
                entries += "script"
                return queue.removeFirstOrNull() ?: BridgeLauncher.ShellResult(-1, "")
            }
        }
    }

    @Test
    fun `a phone process restart sends its start marker before the script and its end marker after it`() = runTest {
        val timeline = Timeline()
        val actions = RootRestartActions(
            timeline.shell(ok("restarted\n")),
            StandardTestDispatcher(testScheduler),
            markers = timeline.markers,
            wallMs = { 1_000L },
        )

        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.DONE)
        val txn = RootRestartActions.TXN_BASE + 1_000_000L
        assertThat(timeline.entries).containsExactly(
            "mark ${RootRestartActions.PHONE_ACTION} $txn start",
            "script",
            "mark ${RootRestartActions.PHONE_ACTION} $txn DONE",
        ).inOrder()
    }

    @Test
    fun `a modem restart is marked too, and a failed restart sends its end marker with the outcome`() = runTest {
        val timeline = Timeline()
        val actions = RootRestartActions(
            timeline.shell(ok(listing), ok("started\n"), ok("offline\n")),
            StandardTestDispatcher(testScheduler),
            markers = timeline.markers,
            wallMs = { 1_000L },
        )

        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.FAILED)
        assertThat(timeline.entries.first()).startsWith("mark ${RootRestartActions.MODEM_ACTION} ")
        assertThat(timeline.entries.filter { it == "script" }).hasSize(3)
        assertThat(timeline.entries.last()).endsWith(" FAILED")
    }

    @Test
    fun `marker transaction IDs are above every journal ID and rise also when the clock stands still`() = runTest {
        val timeline = Timeline()
        val actions = RootRestartActions(
            timeline.shell(ok("restarted\n"), ok("restarted\n")),
            StandardTestDispatcher(testScheduler),
            markers = timeline.markers,
            wallMs = { 1_795_210_000_000L },
        )

        actions.restartPhoneProcess()
        actions.restartPhoneProcess()
        val txns = timeline.entries.filter { it.startsWith("mark") }.map { it.split(' ')[2].toLong() }
        assertThat(txns).hasSize(4)
        assertThat(txns[0]).isEqualTo(txns[1])
        assertThat(txns[2]).isEqualTo(txns[3])
        assertThat(txns[2]).isGreaterThan(txns[0])
        // A journal ID is the wall time in microseconds.
        assertThat(txns[0]).isGreaterThan(1_795_210_000_000L * 1_000L)
    }

    @Test
    fun `an action that does not run sends no marker`() = runTest(UnconfinedTestDispatcher()) {
        val timeline = Timeline()
        val busy = RootRestartActions(
            timeline.shell(ok("restarted\n")),
            StandardTestDispatcher(testScheduler),
            calls = FakeCallContext(CallActivity.CALL),
            markers = timeline.markers,
        )
        assertThat(busy.restartPhoneProcess()).isEqualTo(RestartOutcome.CALL_ACTIVE)
        assertThat(timeline.entries).isEmpty()

        val actions = RootRestartActions(
            timeline.shell(ok("restarted\n")),
            StandardTestDispatcher(testScheduler),
            markers = timeline.markers,
        )
        val first = async { actions.restartPhoneProcess() }
        assertThat(actions.restartModem()).isEqualTo(RestartOutcome.ALREADY_RUNNING)
        assertThat(first.await()).isEqualTo(RestartOutcome.DONE)
        assertThat(timeline.entries.count { it.startsWith("mark ${RootRestartActions.MODEM_ACTION}") }).isEqualTo(0)
        assertThat(timeline.entries.count { it.startsWith("mark ${RootRestartActions.PHONE_ACTION}") }).isEqualTo(2)
    }

    @Test
    fun `a marker that cannot be sent does not stop the restart`() = runTest {
        val shell = TestShell(ok("restarted\n"))
        val broken = RestartMarkers { _, _, _ -> throw IllegalStateException("synthetic marker failure") }
        val actions = RootRestartActions(shell, StandardTestDispatcher(testScheduler), markers = broken)

        assertThat(actions.restartPhoneProcess()).isEqualTo(RestartOutcome.DONE)
        assertThat(shell.scripts).hasSize(1)
    }

    @Test
    fun `bus markers are device-wide enforcement events of the restart feature, never the applied phase`() = runTest {
        val bus = FakeEventBus()
        val markers = BusRestartMarkers(bus, wallMs = { 1_000L }, elapsedNs = { 5_000_000_000L })

        markers.mark(RootRestartActions.PHONE_ACTION, 42L, null)
        markers.mark(RootRestartActions.PHONE_ACTION, 42L, RestartOutcome.DONE)
        markers.mark(RootRestartActions.MODEM_ACTION, 43L, RestartOutcome.NO_ROOT)

        val events = bus.publishedEvents
        assertThat(events.map { it.enforcement_event?.phase }).containsExactly(
            EnforcementEvent.Phase.PHASE_BEGIN,
            EnforcementEvent.Phase.PHASE_COMMITTED,
            EnforcementEvent.Phase.PHASE_FAILED,
        ).inOrder()
        for (event in events) {
            assertThat(event.sim).isEqualTo(-1)
            assertThat(event.source).isEqualTo(Source.SOURCE_APP)
            assertThat(event.ts_elapsed_ns).isEqualTo(5_000_000_000L)
            assertThat(event.enforcement_event?.feature_id).isEqualTo(RootRestartActions.MARKER_FEATURE)
            assertThat(event.enforcement_event?.target).isEqualTo(BusRestartMarkers.TARGET)
        }
        assertThat(events.map { it.enforcement_event?.txn_id }).containsExactly(42L, 42L, 43L).inOrder()
        // Sequence numbers rise also when the clock stands still.
        assertThat(events.map { it.seq }).isInStrictOrder()
        for (outcome in RestartOutcome.entries) {
            assertThat(BusRestartMarkers.phaseOf(outcome)).isNotEqualTo(EnforcementEvent.Phase.PHASE_APPLIED)
        }
    }

    @Test
    fun `the poll result is the last line, or null when the poll failed`() {
        assertThat(RootRestartActions.pollResult(ok("running\n\n"))).isEqualTo("running")
        assertThat(RootRestartActions.pollResult(BridgeLauncher.ShellResult(-1, "running"))).isNull()
        assertThat(RootRestartActions.pollResult(ok(""))).isNull()
    }
}
