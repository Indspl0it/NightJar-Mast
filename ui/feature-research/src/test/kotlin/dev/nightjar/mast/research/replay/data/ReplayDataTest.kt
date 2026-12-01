package dev.nightjar.mast.research.replay.data

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ReplayDataTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val identity = object : StreamCipher {
        override fun encrypting(out: OutputStream): OutputStream = out
    }

    private val v1 = AnalyzerVersion("downgrade", "Downgrade", "1", VersionOrigin.BUNDLED)
    private val v2 = AnalyzerVersion("downgrade", "Downgrade", "2", VersionOrigin.PLUGIN)

    private fun finding(key: String, at: Long, verdict: ReplayVerdict) = ReplayFinding(key, at, key, verdict)

    @Test
    fun formatsAreFoundByMagicOrQmdlExtension() {
        val pcap = byteArrayOf(0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte())
        val pcapng = byteArrayOf(0x0A, 0x0D, 0x0D, 0x0A)
        assertThat(CaptureFormat.detect("x.bin", pcap)).isEqualTo(CaptureFormat.PCAP)
        assertThat(CaptureFormat.detect("x.bin", pcapng)).isEqualTo(CaptureFormat.PCAPNG)
        assertThat(CaptureFormat.detect("diag.qmdl", byteArrayOf(0x10, 0x7E))).isEqualTo(CaptureFormat.QMDL)
        assertThat(CaptureFormat.detect("fake.pcap", byteArrayOf(1, 2, 3, 4))).isNull()
        assertThat(CaptureFormat.detect("notes.txt", byteArrayOf(1, 2, 3, 4))).isNull()
    }

    @Test
    fun anImportCopiesHashesAndKeepsTheFileEncryptedInAppStorage() {
        val bytes = byteArrayOf(0x0A, 0x0D, 0x0D, 0x0A) + ByteArray(200_000) { it.toByte() }
        val dir = folder.newFolder("captures")
        val importer = CaptureImporter({ dir }, identity, { 42L })

        val result = importer.import("trace.pcapng", ByteArrayInputStream(bytes)) as CaptureImport.Imported

        val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertThat(result.capture.sha256).isEqualTo(expected)
        assertThat(result.capture.bytes).isEqualTo(bytes.size.toLong())
        assertThat(result.capture.format).isEqualTo(CaptureFormat.PCAPNG)
        assertThat(dir.listFiles()!!.single { it.name.endsWith(".enc") }.readBytes()).isEqualTo(bytes)
    }

    @Test
    fun storedCopiesListFromTheFolderAfterARestart() {
        val dir = folder.newFolder("captures")
        val bytes = byteArrayOf(0x0A, 0x0D, 0x0D, 0x0A) + ByteArray(64)
        val first = CaptureImporter({ dir }, identity, { 42L })
            .import("trace.pcapng", ByteArrayInputStream(bytes)) as CaptureImport.Imported

        // A new importer over the same folder is the app after a restart.
        val stored = CaptureImporter({ dir }, identity, { 99L }).stored()

        assertThat(stored.map { it.capture }).containsExactly(first.capture)
        assertThat(stored.single().savedAtMs).isEqualTo(42L)
    }

    @Test
    fun aCopyWithoutItsSideFileListsWithoutAReplaySourceAndDeleteRemovesBoth() {
        val dir = folder.newFolder("captures")
        val importer = CaptureImporter({ dir }, identity, { 42L })
        val imported = importer.import("a.qmdl", ByteArrayInputStream(ByteArray(32))) as CaptureImport.Imported
        val id = imported.capture.id
        java.io.File(dir, "$id.meta").delete()

        val stored = importer.stored().single()
        assertThat(stored.id).isEqualTo(id)
        assertThat(stored.capture).isNull()

        java.io.File(dir, "$id.meta").writeText("name=x")
        assertThat(importer.delete(id)).isTrue()
        assertThat(dir.listFiles().orEmpty()).isEmpty()
        assertThat(importer.stored()).isEmpty()
    }

    @Test
    fun aMissingFolderListsNothing() {
        val importer = CaptureImporter({ java.io.File(folder.root, "absent") }, identity, { 0L })
        assertThat(importer.stored()).isEmpty()
    }

    @Test
    fun anUnknownFileLeavesNothingBehind() {
        val dir = folder.newFolder("captures")
        val importer = CaptureImporter({ dir }, identity, { 0L })
        assertThat(importer.import("x.txt", ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)))).isEqualTo(CaptureImport.UnknownFormat)
        assertThat(dir.listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun theDiffListsOnlyAOnlyBAndChangedVerdictsInTimeOrder() {
        val a = VersionResult(v1, listOf(finding("k1", 10, ReplayVerdict.LIKELY), finding("k2", 20, ReplayVerdict.INFO), finding("k3", 30, ReplayVerdict.INFO)))
        val b = VersionResult(v2, listOf(finding("k2", 20, ReplayVerdict.WORTH_A_LOOK), finding("k3", 30, ReplayVerdict.INFO), finding("k4", 5, ReplayVerdict.INFO)))
        val rows = ReplayDiff.of(a, b)
        assertThat(rows.map { it::class.simpleName to it.key }).containsExactly(
            "OnlyB" to "k4",
            "OnlyA" to "k1",
            "VerdictChanged" to "k2",
        ).inOrder()
    }

    @Test
    fun aRequestHoldsOneToFourDistinctVersions() {
        val source = ReplaySource.RecorderRange(0, 10)
        assertThat(runCatching { ReplayRequest(source, emptyList()) }.isFailure).isTrue()
        assertThat(runCatching { ReplayRequest(source, listOf(v1, v1)) }.isFailure).isTrue()
        val five = (1..5).map { AnalyzerVersion("a", "A", "$it", VersionOrigin.BUNDLED) }
        assertThat(runCatching { ReplayRequest(source, five) }.isFailure).isTrue()
        assertThat(ReplayRequest(source, listOf(v1, v2)).versions).hasSize(2)
    }

    private class Runner(private val steps: Flow<ReplayProgress>) : ReplayRunner {
        override val canDecodeFiles: Flow<Boolean> = flowOf(true)
        override fun run(request: ReplayRequest): Flow<ReplayProgress> = steps
    }

    private fun TestScope.session(steps: Flow<ReplayProgress>) =
        ReplaySession(Optional.of(Runner(steps)), Optional.empty(), backgroundScope)

    @Test
    fun aRunEndsWithItsResults() = runTest {
        val results = listOf(VersionResult(v1, listOf(finding("k", 1, ReplayVerdict.INFO))))
        val session = session(flowOf(ReplayProgress.Running(0.5f), ReplayProgress.Done(results)))
        val request = ReplayRequest(ReplaySource.RecorderRange(0, 10), listOf(v1))
        assertThat(session.start(request)).isTrue()
        runCurrent()
        assertThat(session.run.value).isEqualTo(RunState.Done(request, results))
    }

    @Test
    fun aDecodeFailureGivesNoFindings() = runTest {
        val session = session(flowOf(ReplayProgress.Running(0.2f), ReplayProgress.Failed("bad frame", decodeError = true)))
        val request = ReplayRequest(ReplaySource.RecorderRange(0, 10), listOf(v1))
        session.start(request)
        runCurrent()
        assertThat(session.run.value).isEqualTo(RunState.Failed(request, "bad frame", decodeError = true))
    }

    @Test
    fun cancelStopsTheRunAndASecondRunWaits() = runTest {
        val session = session(flow { emit(ReplayProgress.Running(0.1f)); awaitCancellation() })
        val request = ReplayRequest(ReplaySource.RecorderRange(0, 10), listOf(v1))
        assertThat(session.start(request)).isTrue()
        runCurrent()
        assertThat(session.start(request)).isFalse()
        session.cancel()
        runCurrent()
        assertThat(session.run.value).isEqualTo(RunState.Cancelled(request))
    }

    @Test
    fun twoQuickStartsBeforeTheRunBeginsStartOnlyOneRun() = runTest {
        val session = session(flow { emit(ReplayProgress.Running(0.1f)); awaitCancellation() })
        val request = ReplayRequest(ReplaySource.RecorderRange(0, 10), listOf(v1))
        assertThat(session.start(request)).isTrue()
        assertThat(session.start(request)).isFalse()
        assertThat(session.run.value).isInstanceOf(RunState.Running::class.java)
    }

    @Test
    fun withoutARunnerNothingStarts() = runTest {
        val session = ReplaySession(Optional.empty(), Optional.empty(), backgroundScope)
        assertThat(session.start(ReplayRequest(ReplaySource.RecorderRange(0, 1), listOf(v1)))).isFalse()
        assertThat(session.runnerAvailable).isFalse()
    }
}
