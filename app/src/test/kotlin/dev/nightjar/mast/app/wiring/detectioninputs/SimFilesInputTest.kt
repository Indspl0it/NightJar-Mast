package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.SimFileChanged
import okio.ByteString.Companion.toByteString
import org.junit.Test

class SimFilesInputTest {

    private val fplmnFile get() = SimFilesInput.WATCHED.first { it.ef == SimFileChanged.Ef.EF_FPLMN }

    @Test
    fun theWatchedFilesAreTheStandardUsimFiles() {
        assertThat(fplmnFile.pathText).isEqualTo("3F00/7FFF/6F7B")
        assertThat(fplmnFile.fileId).isEqualTo(0x6F7B)
        assertThat(fplmnFile.record).isFalse()
        assertThat(SimFilesInput.WATCHED.first { it.ef == SimFileChanged.Ef.EF_SMSP }.record).isTrue()
    }

    @Test
    fun aChangedFileGivesOneEventWithBothHashes() = runTest {
        var round = 0
        val events = SimFilesInput.events(
            slots = { listOf(0) },
            reader = { _, file ->
                val fplmn = file.fileId == 0x6F7B
                SimFilesInput.FileRead.Data(if (fplmn && round >= SimFilesInput.WATCHED.size) byteArrayOf(9) else byteArrayOf(1))
                    .also { round++ }
            },
            wallMs = { 1_700_000_000_000L },
            elapsedNs = { 1L },
            seen = {},
            // The first round remembers the hashes; the second sees the change.
            triggers = flowOf(Unit, Unit),
        ).take(1).toList()

        val change = events.single().sim_file_changed
        assertThat(change?.ef).isEqualTo(SimFileChanged.Ef.EF_FPLMN)
        assertThat(change?.old_sha256).isEqualTo(SimFilesInput.sha256(byteArrayOf(1)).toByteString())
        assertThat(change?.new_sha256).isEqualTo(SimFilesInput.sha256(byteArrayOf(9)).toByteString())
        assertThat(events.single().sim).isEqualTo(0)
    }

    @Test
    fun claimFollowsTheReads() {
        assertThat(SimFilesInput.availability(SimFilesInput.Seen.READ).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(SimFilesInput.availability(SimFilesInput.Seen.REFUSED).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(SimFilesInput.availability(SimFilesInput.Seen.NO_READ).status).isEqualTo(AvailabilityStatus.UNVERIFIED)
    }

    @Test
    fun aRefusedReadMakesTheClaimUnavailableAndAReadMakesItAvailable() = runTest {
        val rounds = ArrayList<SimFilesInput.Seen>()
        var refuse = true
        SimFilesInput.events(
            slots = { listOf(0) },
            reader = { _, _ -> if (refuse) SimFilesInput.FileRead.Refused else SimFilesInput.FileRead.Data(byteArrayOf(1)) },
            wallMs = { 1L },
            elapsedNs = { 1L },
            seen = { rounds += it; refuse = false },
            triggers = flowOf(Unit, Unit),
        ).toList()

        assertThat(rounds).containsExactly(SimFilesInput.Seen.REFUSED, SimFilesInput.Seen.READ).inOrder()
    }

    @Test
    fun noDataFromTheReaderKeepsTheClaimUnverified() = runTest {
        val rounds = ArrayList<SimFilesInput.Seen>()
        SimFilesInput.events(
            slots = { listOf(0, 7) },
            reader = { _, _ -> SimFilesInput.FileRead.Unavailable },
            wallMs = { 1L },
            elapsedNs = { 1L },
            seen = { rounds += it },
            triggers = flowOf(Unit),
        ).toList()

        assertThat(rounds).containsExactly(SimFilesInput.Seen.NO_READ)
    }
}
