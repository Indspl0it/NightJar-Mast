package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.ProcessCrash
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProcessDeathInputTest {

    private val start = 1_795_536_000_000L
    private val empty = ProcessDeathInput.Cursor(start, emptySet(), emptyList())

    private fun line(seconds: Long, millis: Int, tag: String, body: String): String =
        "$seconds.${millis.toString().padStart(3, '0')}  3529 12397 I $tag: [$body]"

    private val t = start / 1_000L + 10L

    /** A stream of fixed lines. [closed] is true after [close]. */
    private class FakeStream(lines: List<String>) : BridgeLauncher.RootStream {
        private val left = ArrayDeque(lines)
        var closed = false

        override fun readLine(): String? = if (closed) null else left.removeFirstOrNull()

        override fun close() {
            closed = true
        }
    }

    @Test
    fun theScriptPrintsTheMarkThenExecsOneLogcatStream() {
        assertThat(ProcessDeathInput.script(1_795_536_082_045L)).isEqualTo(
            "echo ${ProcessDeathInput.START_MARK}\n" +
                "exec logcat -b events -v epoch -T 1795536082.045 -s am_proc_died:I am_crash:I am_anr:I\n",
        )
        assertThat(ProcessDeathInput.script(-5L)).contains("-T 0.000 ")
        assertThat(ProcessDeathInput.script(0L)).doesNotContain(" -d ")
    }

    @Test
    fun aKillOfThePhoneProcessGivesADeathEvent() {
        val out = line(t, 593, "am_proc_died", "0,25260,com.android.phone,-800,0")

        val (crashes, cursor) = ProcessDeathInput.read(out, empty)

        val (crash, atMs) = crashes.single()
        assertThat(crash.process).isEqualTo(ProcessCrash.Process.PROCESS_PHONE)
        assertThat(crash.package_).isEqualTo("com.android.phone")
        assertThat(crash.pid).isEqualTo(25260)
        assertThat(crash.kind).isEqualTo(ProcessCrash.Kind.KIND_UNSPECIFIED)
        assertThat(crash.signal_or_class).isEqualTo(ProcessDeathInput.DIED)
        assertThat(atMs).isEqualTo(t * 1_000L + 593L)
        assertThat(cursor.markMs).isEqualTo(t * 1_000L + 593L)
    }

    @Test
    fun aJavaCrashThenTheDeathOfTheSamePidGivesOneEvent() {
        val out = listOf(
            line(
                t,
                100,
                "am_crash",
                "0,4100,com.android.phone,952745541,java.lang.IllegalStateException,boom,Phone.java,12,0",
            ),
            line(t, 140, "am_proc_died", "0,4100,com.android.phone,-800,0"),
        ).joinToString("\n")

        val (crashes, _) = ProcessDeathInput.read(out, empty)

        val crash = crashes.single().first
        assertThat(crash.kind).isEqualTo(ProcessCrash.Kind.KIND_JAVA_EXCEPTION)
        assertThat(crash.signal_or_class).isEqualTo("java.lang.IllegalStateException")
    }

    @Test
    fun aNativeCrashGivesTheSignalText() {
        val out = line(t, 1, "am_crash", "0,4200,com.android.phone,0,Native crash,Segmentation fault,unknown,0,0")

        val crash = ProcessDeathInput.read(out, empty).first.single().first

        assertThat(crash.kind).isEqualTo(ProcessCrash.Kind.KIND_NATIVE_SIGNAL)
        assertThat(crash.signal_or_class).isEqualTo("Segmentation fault")
    }

    @Test
    fun anAnrOfAnImsServiceGivesAnAnrEvent() {
        val out = line(t, 1, "am_anr", "0,4300,org.codeaurora.ims,0,Input dispatching timed out")

        val crash = ProcessDeathInput.read(out, empty).first.single().first

        assertThat(crash.process).isEqualTo(ProcessCrash.Process.PROCESS_IMS)
        assertThat(crash.kind).isEqualTo(ProcessCrash.Kind.KIND_ANR)
    }

    @Test
    fun telephonyProcessNamesMapToTheirProcess() {
        assertThat(ProcessDeathInput.processOf("com.android.phone")).isEqualTo(ProcessCrash.Process.PROCESS_PHONE)
        assertThat(ProcessDeathInput.processOf("com.android.phone:sub"))
            .isEqualTo(ProcessCrash.Process.PROCESS_PHONE)
        assertThat(ProcessDeathInput.processOf("com.google.android.cellbroadcastreceiver")).isNull()
        assertThat(ProcessDeathInput.processOf("com.shannon.imsservice")).isEqualTo(ProcessCrash.Process.PROCESS_IMS)
        assertThat(ProcessDeathInput.processOf("dev.nightjar.mast")).isNull()
        assertThat(ProcessDeathInput.processOf("com.android.vending")).isNull()
    }

    @Test
    fun otherProcessesAndBrokenLinesGiveNoEvent() {
        val out = listOf(
            line(t, 10, "am_proc_died", "0,7584,dev.nightjar.mast,100,6"),
            line(t, 11, "am_proc_died", "0,notapid,com.android.phone,0,0"),
            line(t, 12, "am_proc_died", "0,0,com.android.phone,0,0"),
            line(t, 13, "am_proc_died", "0,77"),
            line(t, 14, "am_proc_died", "0,78,com.android.phone;rm -rf,0,0"),
            "--------- beginning of events",
            "garbage",
        ).joinToString("\n")

        assertThat(ProcessDeathInput.read(out, empty).first).isEmpty()
    }

    @Test
    fun linesBeforeTheMarkOrAlreadySeenAtTheMarkAreSkipped() {
        val first = line(t, 500, "am_proc_died", "0,100,com.android.phone,0,0")
        val (_, cursor) = ProcessDeathInput.read(first, empty)
        val older = line(t - 20, 0, "am_proc_died", "0,101,com.android.phone,0,0")
        val sameTimeNew = line(t, 500, "am_proc_died", "0,102,com.android.phone,0,0")

        val (crashes, next) = ProcessDeathInput.read(listOf(older, first, sameTimeNew).joinToString("\n"), cursor)

        assertThat(crashes.map { it.first.pid }).containsExactly(102)
        assertThat(next.atMark).hasSize(2)
    }

    @Test
    fun theEventUsesTheDeviceSlotAndTheLogTime() {
        val crash = ProcessCrash(process = ProcessCrash.Process.PROCESS_PHONE, package_ = "com.android.phone", pid = 9)

        val event = ProcessDeathInput.event(crash, eventMs = 9_000L, nowMs = 10_000L, nowNs = 5_000_000_000L, seq = 7L)

        assertThat(event.sim).isEqualTo(-1)
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.ts_wall_ms).isEqualTo(9_000L)
        assertThat(event.ts_elapsed_ns).isEqualTo(4_000_000_000L)
        assertThat(event.process_crash).isEqualTo(crash)
    }

    @Test
    fun theClaimIsAvailableOnlyAfterARead() {
        assertThat(ProcessDeathInput.availability(ProcessDeathInput.Seen.READ).status)
            .isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ProcessDeathInput.availability(ProcessDeathInput.Seen.NOTHING).status)
            .isNotEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ProcessDeathInput.availability(ProcessDeathInput.Seen.FAILED).status)
            .isNotEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun oneStreamGivesEveryLineAndANewStreamStartsAtTheLastMark() = runTest {
        val io = UnconfinedTestDispatcher(testScheduler)
        val scripts = mutableListOf<String>()
        val seen = mutableListOf<ProcessDeathInput.Seen>()
        val streams = mutableListOf<FakeStream>()
        val mark = ProcessDeathInput.START_MARK
        val opens = ArrayDeque(
            listOf(
                null,
                listOf(
                    mark,
                    line(t, 250, "am_proc_died", "0,25260,com.android.phone,-800,0"),
                    line(t, 260, "am_proc_died", "0,25261,dev.nightjar.mast,100,6"),
                ),
                listOf(mark, line(t + 30, 0, "am_proc_died", "0,25300,com.android.phone,-800,0")),
            ),
        )

        val resume = ResumeSignal()
        val events = mutableListOf<NormalizedEvent>()
        val collector = launch {
            ProcessDeathInput.events(
                shell = { script ->
                    scripts += script
                    opens.removeFirstOrNull()?.let { FakeStream(it).also { s -> streams += s } }
                },
                io = io,
                wallMs = { start },
                elapsedNs = { 100_000_000_000L },
                seen = { seen += it },
                resume = resume,
            ).take(2).toList(events)
        }

        // The shell does not start. No timer opens it again: only a resume event does.
        runCurrent()
        assertThat(scripts).hasSize(1)
        assertThat(events).isEmpty()
        resume.fire()
        runCurrent()
        // The first stream gave its line and ended. The next resume event opens the third one.
        assertThat(scripts).hasSize(2)
        assertThat(events).hasSize(1)
        resume.fire()
        collector.join()

        assertThat(events.map { it.process_crash?.pid }).containsExactly(25260, 25300).inOrder()
        assertThat(events[1].seq).isGreaterThan(events[0].seq)
        assertThat(scripts).hasSize(3)
        assertThat(scripts[0]).contains("-T ${start / 1_000L}.000 ")
        assertThat(scripts[2]).contains("-T $t.260 ")
        assertThat(seen.take(4)).containsExactly(
            ProcessDeathInput.Seen.FAILED,
            ProcessDeathInput.Seen.READ,
            ProcessDeathInput.Seen.FAILED,
            ProcessDeathInput.Seen.READ,
        ).inOrder()
        assertThat(streams.all { it.closed }).isTrue()
    }

    @Test
    fun aShellThatThrowsCountsAsNotStarted() = runTest {
        val io = UnconfinedTestDispatcher(testScheduler)
        var calls = 0
        val seen = mutableListOf<ProcessDeathInput.Seen>()

        val resume = ResumeSignal()
        val events = mutableListOf<NormalizedEvent>()
        val collector = launch {
            ProcessDeathInput.events(
                shell = {
                    calls++
                    if (calls == 1) error("no su")
                    FakeStream(listOf(line(t, 1, "am_anr", "0,4300,org.codeaurora.ims,0,timeout")))
                },
                io = io,
                wallMs = { start },
                elapsedNs = { 1_000_000_000L },
                seen = { seen += it },
                resume = resume,
            ).take(1).toList(events)
        }

        runCurrent()
        assertThat(calls).isEqualTo(1)
        assertThat(events).isEmpty()
        resume.fire()
        collector.join()

        assertThat(events.single().process_crash?.kind).isEqualTo(ProcessCrash.Kind.KIND_ANR)
        assertThat(seen.first()).isEqualTo(ProcessDeathInput.Seen.FAILED)
    }
}
