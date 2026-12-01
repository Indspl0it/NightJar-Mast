package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.slice.SliceKeys
import dev.nightjar.mast.recorder.slice.SliceRow
import dev.nightjar.mast.research.livelog.data.SliceFailure
import dev.nightjar.mast.research.livelog.data.SliceResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OnDemandCaptureSlicerTest {

    /** A writer that finishes at once with [outcome], or never when [outcome] is null. */
    private class FakeWriter(
        var outcome: SliceRow? = null,
        var startOk: Boolean = true,
        var failuresAdded: Long = 0L,
        var finishes: Boolean = true,
        var fileFailuresAdded: Long = 0L,
        var storeFailuresAdded: Long = 0L,
        var why: SliceFailure = SliceFailure.NOT_STARTED,
    ) {
        val running = MutableStateFlow(false)
        val rows = mutableListOf<SliceRow>()
        var failures = 0L
        var fileFailures = 0L
        var storeFailures = 0L
        var lookBackMs = -1L

        fun start(back: Long): Boolean {
            lookBackMs = back
            if (!startOk) return false
            if (finishes) {
                outcome?.let { rows += it }
                failures += failuresAdded
                fileFailures += fileFailuresAdded
                storeFailures += storeFailuresAdded
            } else {
                running.value = true
            }
            return true
        }

        fun slicer(timeoutMs: Long = 1_000L) = OnDemandCaptureSlicer(
            start = ::start,
            running = running,
            bridgeFailures = { failures },
            fileFailures = { fileFailures },
            storeFailures = { storeFailures },
            whyNotStarted = { why },
            onDemandSlices = { rows.toList() },
            timeoutMs = timeoutMs,
        )
    }

    private fun row(id: Long, state: String, size: Long) = SliceRow(
        id = id,
        fromMs = 1_000L,
        toMs = 2_000L,
        fileName = "slice_$id.qmdl",
        sizeBytes = size,
        sha256 = "",
        incidentId = null,
        reason = SliceKeys.REASON_ON_DEMAND,
        state = state,
        createdMs = 3_000L,
    )

    @Test
    fun completeSliceIsSavedWithItsFileNameAndFiveMinuteLookBack() = runTest {
        val writer = FakeWriter(outcome = row(7, SliceKeys.STATE_COMPLETE, 4_096L))
        writer.rows += row(3, SliceKeys.STATE_COMPLETE, 10L)

        val result = writer.slicer().saveLast(5)

        assertThat(result).isEqualTo(SliceResult.Saved("slice_7.qmdl"))
        assertThat(writer.lookBackMs).isEqualTo(300_000L)
    }

    @Test
    fun failedSliceWithoutBridgeFailureIsEmpty() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_FAILED, 0L))

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Empty)
    }

    @Test
    fun failedSliceWithBridgeFailureIsFailed() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_FAILED, 0L), failuresAdded = 1L)

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.BRIDGE))
    }

    @Test
    fun failedSliceWithFileFailureNamesTheFile() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_FAILED, 0L), fileFailuresAdded = 1L)

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.FILE))
    }

    @Test
    fun failedSliceWithStoreFailureNamesTheStore() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_FAILED, 0L), storeFailuresAdded = 1L)

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.STORE))
    }

    @Test
    fun sliceStillWritingAfterTheWriterEndedIsUnknown() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_WRITING, 0L))

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.UNKNOWN))
    }

    @Test
    fun writerThatDoesNotStartGivesItsReason() = runTest {
        for (reason in listOf(SliceFailure.RECORDER_OFF, SliceFailure.RAW_LOG_UNAVAILABLE, SliceFailure.BUSY, SliceFailure.NOT_STARTED)) {
            val writer = FakeWriter(startOk = false, why = reason)

            assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(reason))
        }
    }

    @Test
    fun missingRowIsNoSliceListed() = runTest {
        val writer = FakeWriter(outcome = null)

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.NO_SLICE))
    }

    @Test
    fun missingRowAfterAStoreFailureIsAStoreFailure() = runTest {
        val writer = FakeWriter(outcome = null, storeFailuresAdded = 1L)

        assertThat(writer.slicer().saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.STORE))
    }

    @Test
    fun writerThatNeverEndsTimesOutAsFailed() = runTest {
        val writer = FakeWriter(finishes = false)

        assertThat(writer.slicer(timeoutMs = 10L).saveLast(5)).isEqualTo(SliceResult.Failed(SliceFailure.TIMEOUT))
    }

    @Test
    fun lookBackIsClampedToTheWriterLimit() = runTest {
        val writer = FakeWriter(outcome = row(1, SliceKeys.STATE_COMPLETE, 1L))

        writer.slicer().saveLast(90)

        assertThat(writer.lookBackMs).isEqualTo(30L * 60_000L)
    }
}
