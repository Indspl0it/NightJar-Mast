package dev.nightjar.mast.app.wiring.replay

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.replay.runner.ReplayRunRecord
import dev.nightjar.mast.recorder.replay.runner.ReplayRunState
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test

class StoreReplayRunStoreTest {

    private val record = ReplayRunRecord(
        id = 5,
        createdMs = 100,
        sourceRef = "0..10 all SIMs",
        analyzers = "[]",
        state = ReplayRunState.RUNNING,
        checkpoint = "checkpoint".encodeUtf8(),
        summary = "{}",
        finishedMs = null,
    )

    @Test
    fun `a record survives the trip through a row`() {
        val row = StoreReplayRunStore.rowOf(record)

        assertThat(row.source).isEqualTo(StoreReplayRunStore.SOURCE_RECORDER)
        assertThat(row.state).isEqualTo("running")
        assertThat(StoreReplayRunStore.recordOf(row)).isEqualTo(record)
    }

    @Test
    fun `an unknown state key reads as failed, so the run never runs`() {
        val row = StoreReplayRunStore.rowOf(record).copy(state = "paused")

        assertThat(StoreReplayRunStore.recordOf(row).state).isEqualTo(ReplayRunState.FAILED)
    }

    @Test
    fun `a run with no checkpoint and no source text reads back empty`() {
        val row = StoreReplayRunStore.rowOf(record.copy(checkpoint = null)).copy(sourceRef = null)

        val back = StoreReplayRunStore.recordOf(row)

        assertThat(back.checkpoint).isNull()
        assertThat(back.sourceRef).isEmpty()
    }
}
