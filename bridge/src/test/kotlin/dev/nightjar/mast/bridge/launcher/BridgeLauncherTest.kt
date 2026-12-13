package dev.nightjar.mast.bridge.launcher

import dev.nightjar.mast.bridge.launcher.BridgeLauncher.ShellResult
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

class BridgeLauncherTest {

    /** A root shell that answers by script and records every script. It never runs a process. */
    private class FakeShell : BridgeLauncher.RootShell {
        var root = true
        var provider: Pair<String, String>? = "magisk" to "27.0:MAGISK"
        var installedHash: String? = null
        var installExit = 0
        var hashAfterInstall: String? = null

        /** The exit code of the module start script; 0 means the module supervisor started the bridge. */
        var moduleExit = 0
        // The uid file starts with the uid of these tests, as after an earlier launch.
        val files = mutableMapOf(BridgeLauncher.UID_PATH to "10123")
        var pin: String?
            get() = files[BridgeLauncher.PIN_PATH]
            set(value) {
                if (value == null) files.remove(BridgeLauncher.PIN_PATH) else files[BridgeLauncher.PIN_PATH] = value
            }
        val scripts = mutableListOf<String>()

        /**
         * How long the old daemon runs after the stop request. A positive value means the process
         * exits when the wait on its instance lock ends. A negative value means it never exits.
         */
        var processPolls = 0

        override fun run(script: String, timeoutMs: Long): ShellResult {
            scripts += script
            return when {
                script == BridgeLauncher.SCRIPT_ID -> if (root) ShellResult(0, "0\n") else ShellResult(1, "")
                script.contains("magisk -v") || script.contains("ksud -V") || script.contains("apd -V") -> {
                    val p = provider
                    if (p != null && script.contains(p.first)) ShellResult(0, p.second + "\n") else ShellResult(1, "")
                }
                script.startsWith("[ -f /data/adb/nightjar-mast/") && script.contains("&& cat ") -> {
                    val path = script.substringAfter("&& cat ").trim()
                    files[path]?.let { ShellResult(0, it + "\n") } ?: ShellResult(1, "")
                }
                script.contains(".partial") && script.contains("echo ") -> {
                    val match = Regex("echo ([0-9a-f]{64}|[0-9]{1,5}) > (\\S+)\\.partial").find(script)
                    if (match != null) files[match.groupValues[2]] = match.groupValues[1]
                    ShellResult(0, "")
                }
                script == BridgeLauncher.SCRIPT_WAIT_RELEASE -> {
                    // The wait on the lock ends when the old process exits.
                    if (processPolls > 0) processPolls = 0
                    ShellResult(0, "")
                }
                script == BridgeLauncher.SCRIPT_PIDOF -> {
                    val running = processPolls != 0
                    if (running) ShellResult(0, "4242\n") else ShellResult(1, "")
                }
                script.contains("nj_bridge_restart") -> ShellResult(moduleExit, "")
                script == BridgeLauncher.SCRIPT_INSTALLED_HASH ->
                    installedHash?.let { ShellResult(0, "$it  -\n") } ?: ShellResult(1, "")
                script.contains("mv -f") -> {
                    if (installExit == 0) installedHash = hashAfterInstall
                    ShellResult(installExit, "")
                }
                else -> ShellResult(0, "")
            }
        }

        fun installs() = scripts.count { it.contains("mv -f") }
        fun starts() = scripts.filter { it.contains("setsid") }
        fun kills() = scripts.count { it == BridgeLauncher.SCRIPT_KILL }
        fun moduleStarts() = scripts.count { it.contains("nj_bridge_restart") }
        fun processChecks() = scripts.count { it == BridgeLauncher.SCRIPT_PIDOF }
    }

    /** A ready pipe that gives [lines] and then ends, or blocks after them when [endless] is true. */
    private class FakePipe(private val lines: List<String>, private val endless: Boolean = false) :
        BridgeLauncher.RootStream {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Any>()
        @Volatile var closed = false

        init {
            lines.forEach { queue.add(it) }
            if (!endless) queue.add(END)
        }

        override fun readLine(): String? {
            val line = queue.take()
            return if (line === END) null else line as String
        }

        override fun close() {
            closed = true
            queue.add(END)
        }

        private companion object {
            val END = Any()
        }
    }

    private var pipe: FakePipe? = null
    private val pipeScripts = mutableListOf<String>()

    private lateinit var libDir: File
    private lateinit var expected: String
    private val shell = FakeShell()
    private var alive = false
    private var aliveAfterStart = true
    private var shutdowns = 0
    private var shutdownWorks = true
    private val recorded = mutableListOf<Pair<RootProvider, String>>()
    private val aliveWaits = mutableListOf<Long>()
    private var started = 0

    @Before
    fun setUp() {
        libDir = Files.createTempDirectory("lib").toFile()
        File(libDir, BridgeLauncher.LIBRARY_NAME).writeBytes("bridge binary".toByteArray())
        expected = BridgeLauncher.sha256(File(libDir, BridgeLauncher.LIBRARY_NAME))
        shell.hashAfterInstall = expected
    }

    @After
    fun tearDown() {
        libDir.deleteRecursively()
    }

    private fun launcher(
        sha: String = expected,
        dir: File = libDir,
        devicePath: String = "/data/app/~~test/dev.nightjar.mast-1/lib/arm64/libnjbridge.so",
        certPin: String? = null,
        withPipe: Boolean = false,
        readyWaitMs: Long = BridgeLauncher.START_WAIT_MS,
    ) = BridgeLauncher(
        shell = shell,
        nativeLibraryDir = dir,
        expectedSha256 = sha,
        appUid = 10_123,
        probe = { alive },
        stopper = {
            shutdowns++
            if (shutdownWorks) alive = false
            shutdownWorks
        },
        recorder = { p, v -> recorded += p to v },
        awaitAlive = { ms ->
            aliveWaits += ms
            val moduleStarted = shell.moduleExit == 0 && shell.moduleStarts() > 0
            if (aliveAfterStart && (shell.starts().isNotEmpty() || pipeScripts.isNotEmpty() || moduleStarted)) alive = true
            alive
        },
        onStarted = { started++ },
        shellPath = { devicePath },
        certPin = certPin,
        readyWaitMs = readyWaitMs,
        startShell = if (withPipe) {
            BridgeLauncher.RootStreamShell { script ->
                pipeScripts += script
                pipe
            }
        } else {
            null
        },
    )

    @Test
    fun aModuleBridgeThatDiffersByContentIsInstalledStoppedNormallyAndStartedByTheModule() {
        // Same app version, new bridge bytes: only the content tells them apart.
        shell.installedHash = "c".repeat(64)
        alive = true

        val result = launcher().refreshModuleBridge()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        assertEquals(1, shell.installs())
        // The normal stop over IPC: the bridge puts the original DIAG mask back on its way out.
        assertEquals(1, shutdowns)
        assertEquals(0, shell.kills())
        assertEquals(1, shell.moduleStarts())
        assertTrue(shell.starts().isEmpty(), "the module starts the bridge, not the app")
        val installAt = shell.scripts.indexOfFirst { it.contains("mv -f") }
        val startAt = shell.scripts.indexOfFirst { it.contains("nj_bridge_restart") }
        assertTrue(installAt in 0 until startAt, "the new file is in place before the start")
        assertEquals(1, started)
    }

    @Test
    fun aCurrentModuleBridgeIsLeftAloneAlsoWhenItDoesNotRunYet() {
        shell.installedHash = expected
        for (running in listOf(true, false)) {
            alive = running
            assertEquals(LaunchResult.AlreadyRunning(RootProvider.Magisk), launcher().refreshModuleBridge())
        }
        assertEquals(0, shell.installs())
        assertEquals(0, shutdowns)
        assertEquals(0, shell.moduleStarts())
        assertTrue(shell.starts().isEmpty())
    }

    @Test
    fun aModuleThatCannotStartTheBridgeLetsTheAppStartIt() {
        shell.installedHash = "c".repeat(64)
        shell.moduleExit = BridgeLauncher.MODULE_START_OLD
        alive = true

        val result = launcher().refreshModuleBridge()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        assertEquals(1, shell.moduleStarts())
        assertTrue(shell.starts().single().contains("daemon --app-uid 10123 --level l1"))
    }

    @Test
    fun aModuleBridgeThatIgnoresTheStopRequestGetsSigtermFirst() {
        shell.installedHash = "c".repeat(64)
        alive = true
        shutdownWorks = false
        shell.processPolls = 1

        launcher().refreshModuleBridge()

        assertEquals(1, shell.kills())
        assertTrue(BridgeLauncher.SCRIPT_KILL.lineSequence().first().contains("-TERM"))
    }

    @Test
    fun aStopRequestThatDoesNotGoOutSendsSigtermWithoutAWaitFirst() {
        shell.installedHash = "c".repeat(64)
        alive = true
        // No client session yet: the start-up check runs before the first connection.
        shutdownWorks = false
        shell.processPolls = 1

        launcher().refreshModuleBridge()

        val kill = shell.scripts.indexOf(BridgeLauncher.SCRIPT_KILL)
        val firstWait = shell.scripts.indexOf(BridgeLauncher.SCRIPT_WAIT_RELEASE)
        assertTrue(kill >= 0 && (firstWait < 0 || firstWait > kill), "SIGTERM comes before any wait on the lock")
    }

    @Test
    fun aPackagedBinaryThatDoesNotMatchItsHashIsNeverInstalledForTheModule() {
        shell.installedHash = "c".repeat(64)
        assertEquals(LaunchResult.PackagedHashMismatch, launcher(sha = "d".repeat(64)).refreshModuleBridge())
        assertEquals(0, shell.installs())
        assertEquals(0, shell.moduleStarts())
    }

    @Test
    fun theModuleStartScriptUsesTheModuleSupervisorAndRefusesADisabledModule() {
        val script = BridgeLauncher.moduleStartScript()
        assertTrue(script.contains("M=/data/adb/modules/nightjar_mast"))
        assertTrue(script.contains("\"${'$'}M/disable\"") && script.contains("\"${'$'}M/remove\""))
        assertTrue(script.contains("nj_bridge_restart ${BridgeLauncher.BRIDGE_PATH}"))
        assertTrue(!script.contains("--level l1"), "the module starts its own level")
    }

    @Test
    fun onlyTheTwoAppFilesCanBeWritten() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.appFileScript("/data/adb/x", pinA) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.readAppFileScript("/etc/passwd") }
    }

    private val pinA = "a".repeat(64)
    private val pinB = "b".repeat(64)

    @Test
    fun aRunningBridgeWithTheSamePinIsLeftAlone() {
        shell.installedHash = expected
        shell.pin = pinA
        alive = true

        val result = launcher(certPin = pinA).ensureRunning()

        assertEquals(LaunchResult.AlreadyRunning(RootProvider.Magisk), result)
        assertEquals(0, shutdowns)
    }

    @Test
    fun aRunningBridgeWithAnotherPinIsStoppedAndStartedWithTheNewPin() {
        shell.installedHash = expected
        shell.pin = pinB
        alive = true
        // The old daemon refuses the app session, so the polite stop fails.
        shutdownWorks = false

        val result = launcher(certPin = pinA).ensureRunning()

        assertEquals(pinA, shell.pin)
        assertEquals(1, shutdowns)
        assertEquals(1, shell.kills())
        assertEquals(0, shell.installs())
        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = false), result)
    }

    @Test
    fun noPinFileWritesItBeforeTheFirstStart() {
        val result = launcher(certPin = pinA).ensureRunning()

        assertEquals(pinA, shell.pin)
        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        val writeAt = shell.scripts.indexOfFirst { it.contains("app.pin.partial") }
        val startAt = shell.scripts.indexOfFirst { it.contains("setsid") }
        assertTrue(writeAt in 0 until startAt, "the pin file is written before the start")
    }

    @Test
    fun aBadPinIsRefused() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { launcher(certPin = "XYZ").ensureRunning() }
    }

    @Test
    fun aFreshPhoneGetsTheBridgeInstalledAndStartedDetached() {
        val result = launcher().ensureRunning()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        assertEquals(1, shell.installs())
        val install = shell.scripts.single { it.contains("mv -f") }
        assertTrue(install.contains(expected), "the install checks the expected hash")
        assertTrue(install.contains("chmod 0700") && install.contains("chown 0:0"))
        val start = shell.starts().single()
        assertTrue(start.contains("setsid ${BridgeLauncher.BRIDGE_PATH} daemon --app-uid 10123 --level l1"))
        assertTrue(start.trimEnd().endsWith("&"), "the daemon is detached")
    }

    @Test
    fun aRunningCurrentBridgeIsLeftAlone() {
        shell.installedHash = expected
        alive = true

        val result = launcher().ensureRunning()

        assertEquals(LaunchResult.AlreadyRunning(RootProvider.Magisk), result)
        assertEquals(0, shell.installs())
        assertTrue(shell.starts().isEmpty(), "no second instance starts")
    }

    @Test
    fun aCurrentBridgeThatIsNotRunningIsStartedWithoutAnInstall() {
        shell.installedHash = expected

        val result = launcher().ensureRunning()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = false), result)
        assertEquals(0, shell.installs())
        assertEquals(1, shell.starts().size)
    }

    @Test
    fun anAppUpdateStopsTheOldBridgeInstallsTheNewOneAndStartsIt() {
        shell.installedHash = "a".repeat(64)
        alive = true

        val result = launcher().ensureRunning()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        assertEquals(1, shutdowns)
        val order = shell.scripts.indexOfFirst { it.contains("mv -f") } to shell.scripts.indexOfFirst { it.contains("setsid") }
        assertTrue(order.first in 0 until order.second, "install before start")
    }

    @Test
    fun anUpdateWaitsUntilTheOldProcessHasExitedBeforeTheStart() {
        shell.installedHash = "a".repeat(64)
        alive = true
        // The socket closes at once, but the old process needs the wait on its lock to exit.
        shell.processPolls = 3

        val result = launcher().ensureRunning()

        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
        assertEquals(0, shell.kills(), "a process that exits in time is not killed")
        assertTrue(
            shell.scripts.contains(BridgeLauncher.SCRIPT_WAIT_RELEASE),
            "the launcher waits on the instance lock, not in a loop",
        )
        val lastCheck = shell.scripts.indexOfLast { it == BridgeLauncher.SCRIPT_PIDOF }
        val start = shell.scripts.indexOfFirst { it.contains("setsid") }
        assertTrue(lastCheck in 0 until start, "the new bridge starts only after the old process is gone")
    }

    @Test
    fun anOldProcessThatDoesNotExitIsKilled() {
        shell.installedHash = "a".repeat(64)
        alive = true
        shell.processPolls = -1

        launcher().ensureRunning()

        assertEquals(1, shell.kills())
        val kill = shell.scripts.indexOf(BridgeLauncher.SCRIPT_KILL)
        val start = shell.scripts.indexOfFirst { it.contains("setsid") }
        assertTrue(kill in 0 until start, "the kill runs before the start")
    }

    @Test
    fun anUpdateInstallsTheNewFileBeforeItStopsTheOldBridge() {
        shell.installedHash = "a".repeat(64)
        alive = true

        launcher().ensureRunning()

        val install = shell.scripts.indexOfFirst { it.contains("mv -f") }
        val release = shell.scripts.indexOf(BridgeLauncher.SCRIPT_WAIT_RELEASE)
        assertTrue(install in 0 until release, "the module supervisor must find the new file when it restarts")
        assertEquals(1, shutdowns)
    }

    @Test
    fun aNewAppUidAfterAReinstallIsWrittenAndTheBridgeRestarts() {
        shell.installedHash = expected
        shell.files[BridgeLauncher.UID_PATH] = "10099"
        alive = true

        val result = launcher().ensureRunning()

        assertEquals("10123", shell.files[BridgeLauncher.UID_PATH])
        assertEquals(1, shutdowns)
        assertEquals(1, shell.starts().size)
        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = false), result)
    }

    @Test
    fun aBridgeThatHoldsTheLockButDoesNotAnswerIsStopped() {
        shell.installedHash = expected
        alive = false
        shell.processPolls = 2

        val result = launcher().ensureRunning()

        assertTrue(shell.scripts.contains(BridgeLauncher.SCRIPT_WAIT_RELEASE))
        assertEquals(1, shell.starts().size)
        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = false), result)
    }

    @Test
    fun processScriptsMatchTheExactInstalledPathNeverABareName() {
        val scripts = listOf(BridgeLauncher.SCRIPT_PIDOF, BridgeLauncher.SCRIPT_KILL)
        for (script in scripts) {
            assertTrue(script.contains("-f '^/data/adb/nightjar-mast/bin/nightjar(-mast)?-bridge( |$)'"), script)
            assertFalse(script.contains("pidof"), script)
            // The kill script waits on the instance lock with `flock -x`. No other exact-name flag.
            assertFalse(script.replace("flock -x", "flock").contains(" -x "), script)
        }
        assertEquals("/data/adb/nightjar-mast/bin/nightjar-mast-bridge", BridgeLauncher.BRIDGE_PATH)
    }

    @Test
    fun onlyTheThreeAppFilesTakeTheirOwnValueShape() {
        BridgeLauncher.appFileScript(BridgeLauncher.UID_PATH, "10123")
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            BridgeLauncher.appFileScript(BridgeLauncher.UID_PATH, "a".repeat(64))
        }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            BridgeLauncher.appFileScript(BridgeLauncher.PIN_PATH, "10123")
        }
    }

    @Test
    fun noRootGivesRootUnavailableAndRunsNothingElse() {
        shell.root = false

        assertEquals(LaunchResult.RootUnavailable, launcher().ensureRunning())
        assertEquals(listOf(BridgeLauncher.SCRIPT_ID), shell.scripts)
    }

    @Test
    fun theProviderIsDetectedAndRecorded() {
        shell.provider = "ksud" to "v1.0.3"
        shell.installedHash = expected
        alive = true

        assertEquals(LaunchResult.AlreadyRunning(RootProvider.KernelSu), launcher().ensureRunning())
        assertEquals(listOf(RootProvider.KernelSu to "v1.0.3"), recorded)
    }

    @Test
    fun anUnknownProviderIsRecordedAsUnknown() {
        shell.provider = null
        shell.installedHash = expected
        alive = true

        assertEquals(LaunchResult.AlreadyRunning(RootProvider.Unknown), launcher().ensureRunning())
        assertEquals(listOf(RootProvider.Unknown to ""), recorded)
    }

    @Test
    fun aBuildWithoutTheBinaryRefusesToStart() {
        assertEquals(LaunchResult.NotBuilt, launcher(sha = "").ensureRunning())
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun aPackagedBinaryThatDoesNotMatchIsNeverInstalled() {
        assertEquals(LaunchResult.PackagedHashMismatch, launcher(sha = "b".repeat(64)).ensureRunning())
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun aFailedInstallIsReported() {
        shell.installExit = BridgeLauncher.INSTALL_HASH_FAILED

        val result = assertIs<LaunchResult.InstallFailed>(launcher().ensureRunning())

        assertEquals("copied file does not match", result.reason)
        assertTrue(shell.starts().isEmpty())
    }

    @Test
    fun anInstalledCopyThatStillDoesNotMatchIsReported() {
        shell.hashAfterInstall = "c".repeat(64)

        assertIs<LaunchResult.InstallFailed>(launcher().ensureRunning())
        assertTrue(shell.starts().isEmpty())
    }

    @Test
    fun aBridgeThatNeverAnswersTimesOut() {
        aliveAfterStart = false

        assertEquals(LaunchResult.StartTimedOut, launcher().ensureRunning())
        assertEquals(listOf(BridgeLauncher.START_WAIT_MS), aliveWaits)
        assertEquals(1, started)
    }

    @Test
    fun theLauncherConnectsAfterTheReadyLineAndClosesThePipe() {
        pipe = FakePipe(listOf("noise", BridgeLauncher.READY_LINE))
        aliveAfterStart = false
        alive = false
        val launcher = launcher(withPipe = true)

        // The client connects on onStarted, which comes after the ready line.
        val result = launcher.ensureRunning()

        assertEquals(1, started)
        assertTrue(pipe!!.closed, "the pipe closes so that the daemon never writes to it again")
        val script = pipeScripts.single()
        assertTrue(script.contains("setsid ${BridgeLauncher.BRIDGE_PATH} daemon --app-uid 10123 --level l1"))
        assertTrue(script.contains("</dev/null 2>/dev/null &") && !script.contains(">/dev/null 2"))
        assertTrue(shell.starts().isEmpty(), "the start did not use the output-dropping script")
        assertEquals(LaunchResult.StartTimedOut, result)
        assertEquals(listOf(BridgeLauncher.START_WAIT_MS), aliveWaits)
    }

    @Test
    fun aDaemonThatExitsBeforeTheReadyLineIsReportedWithoutAWait() {
        pipe = FakePipe(emptyList())
        aliveAfterStart = false

        assertEquals(LaunchResult.StartTimedOut, launcher(withPipe = true).ensureRunning())
        assertTrue(aliveWaits.isEmpty(), "no wait: the output ended, so the daemon is gone")
        assertEquals(1, started)
    }

    @Test
    fun aReadyLineThenALiveConnectionIsAStart() {
        pipe = FakePipe(listOf(BridgeLauncher.READY_LINE))

        assertEquals(
            LaunchResult.Started(RootProvider.Magisk, updated = true),
            launcher(withPipe = true).ensureRunning(),
        )
    }

    @Test
    fun aDaemonThatWritesNoReadyLineEndsAtTheOneStartTimeout() {
        pipe = FakePipe(listOf("hello"), endless = true)

        val result = launcher(withPipe = true, readyWaitMs = 200L).ensureRunning()

        assertTrue(pipe!!.closed)
        assertEquals(LaunchResult.Started(RootProvider.Magisk, updated = true), result)
    }

    @Test
    fun aShellThatDoesNotOpenThePipeFallsBackToTheDetachedStart() {
        pipe = null

        launcher(withPipe = true).ensureRunning()

        assertEquals(1, shell.starts().size)
    }

    @Test
    fun anUnsafeLibraryPathIsRefused() {
        val odd = File(libDir, "a b'c").apply { mkdirs() }
        File(odd, BridgeLauncher.LIBRARY_NAME).writeBytes("bridge binary".toByteArray())

        val result = assertIs<LaunchResult.InstallFailed>(
            launcher(dir = odd, devicePath = "/data/app/a b'c/libnjbridge.so").ensureRunning(),
        )

        assertEquals("unsafe library path", result.reason)
        assertTrue(shell.scripts.isEmpty())
    }

    @Test
    fun scriptsHoldOnlyFixedTextAndCheckedValues() {
        val install = BridgeLauncher.installScript("/data/app/x/lib/arm64/libnjbridge.so", expected)
        assertFalse(install.contains("\$(" + "cat"))
        assertTrue(install.lines().none { it.contains(";") && it.contains("rm -rf") })
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.installScript("/data/app/x/../y", expected) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.installScript("/data/app/\$(id)", expected) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.installScript("/data/app/x", "not-a-hash") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.startScript(-1) }
    }

    @Test
    fun aCommandAsAnotherUidIsQuotedAndBadInputIsRefused() {
        assertEquals(
            "su 1001 -c 'service call oplus_telephony_ext 49 i32 1'\n",
            BridgeLauncher.scriptAsUid(1001, "service call oplus_telephony_ext 49 i32 1"),
        )
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(-1, "id") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(100_000, "id") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(1001, "") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(1001, "id'; reboot; '") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(1001, "id\nreboot") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { BridgeLauncher.scriptAsUid(1001, "x".repeat(513)) }
    }
}
