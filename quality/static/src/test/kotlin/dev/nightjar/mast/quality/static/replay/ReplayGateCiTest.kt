package dev.nightjar.mast.quality.static.replay

import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import java.util.ServiceLoader
import org.junit.Test

/**
 * The replay gate on the real corpus, as CI runs it.
 *
 * - Mode: environment variable `NIGHTJAR_REPLAY_MODE` (`fast` for pull requests, `full` for the
 *   nightly run). Default `fast`.
 * - Downloaded GPL fixtures: `NIGHTJAR_REPLAY_DOWNLOAD_DIR`, default `build/replay-corpus`.
 * - Report: `NIGHTJAR_REPLAY_REPORT_DIR`, default `build/reports/replay`.
 * - Engine: the [ReplayDriver] registered for [ServiceLoader]. With no engine, the gate does not
 *   run: the test checks that the manifest and the baseline read and are empty, writes a report
 *   whose status is "not available: no replay engine", and asserts that status (not a pass). A
 *   manifest or baseline with entries and no registered engine fails.
 */
class ReplayGateCiTest {

    @Test
    fun theCorpusPassesTheReplayGate() {
        val root = repositoryRoot()
        val corpusDir = File(root, "quality/corpus")
        val downloadDir = File(setting("NIGHTJAR_REPLAY_DOWNLOAD_DIR") ?: "build/replay-corpus")
        val reportDir = File(setting("NIGHTJAR_REPLAY_REPORT_DIR") ?: "build/reports/replay")
        val mode = when (val m = setting("NIGHTJAR_REPLAY_MODE")?.lowercase() ?: "fast") {
            "fast" -> ReplayMode.FAST
            "full" -> ReplayMode.FULL
            else -> throw AssertionError("NIGHTJAR_REPLAY_MODE $m is not fast or full")
        }
        val fixtures = CorpusManifest.read(File(corpusDir, "manifest.yaml").readText(), corpusDir, downloadDir)
        val baselineText = checkNotNull(javaClass.getResource("/replay-baseline.json")) { "replay-baseline.json is missing" }
            .readText()
        val baseline = ReplayBaseline.read(baselineText)

        val drivers = ServiceLoader.load(ReplayDriver::class.java).toList()
        assertWithMessage("more than one replay engine is registered").that(drivers.size).isAtMost(1)
        val driver = drivers.singleOrNull()
        if (driver == null) {
            // No engine yet: the gate did not run. That is recorded as "not available", never as a
            // pass. A corpus or a baseline without an engine is a failure, because then a gate is due.
            assertWithMessage("the manifest has entries but no replay engine is registered").that(fixtures).isEmpty()
            assertWithMessage("the baseline has analyzers but no replay engine is registered")
                .that(baseline.entries).isEmpty()
            val result = GateResult.notAvailable(mode, GateResult.NO_ENGINE)
            ReplayReport.write(result, baseline, reportDir)
            assertWithMessage("gate status").that(result.status).isEqualTo("not available: no replay engine")
            assertWithMessage("gate passed").that(result.passed).isFalse()
            assertWithMessage("text report")
                .that(File(reportDir, ReplayReport.TEXT_FILE).readText())
                .contains("not available: no replay engine")
            assertWithMessage("JSON report")
                .that(File(reportDir, ReplayReport.JSON_FILE).readText())
                .contains("\"status\": \"not available: no replay engine\"")
            return
        }
        val result = ReplayGate(driver, baseline).run(fixtures, mode)
        ReplayReport.write(result, baseline, reportDir)

        assertWithMessage("replay gate failures (report in $reportDir):\n" + result.failures.joinToString("\n"))
            .that(result.failures).isEmpty()
    }

    private fun setting(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

    private fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "quality/corpus").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("repository root not found above ${System.getProperty("user.dir")}")
    }
}
