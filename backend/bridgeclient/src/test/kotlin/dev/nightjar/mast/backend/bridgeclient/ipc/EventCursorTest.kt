package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.EventBatch
import org.junit.Test

class EventCursorTest {

    private fun batch(first: Long?, last: Long?, vararg seqs: Long, marker: Boolean = false, dropped: Int = 0) =
        EventBatch(
            first_seq = first,
            last_seq = last,
            events = (if (marker) listOf(FakeBridge.gapMarker()) else emptyList()) + seqs.map { FakeBridge.event(it) },
            dropped = dropped,
        )

    @Test
    fun firstPlanStartsAfterTheNewestEventOrAtTheOldestOfAnEmptyRing() {
        assertThat(EventCursor().planResume(ringLast = 41L))
            .isEqualTo(EventCursor.ResumePlan(42L, ringReset = false, historyUnknown = true))
        assertThat(EventCursor().planResume(ringLast = null)).isEqualTo(EventCursor.ResumePlan(0L, ringReset = false))
    }

    @Test
    fun laterPlanResumesAfterTheLastCommittedBatch() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        val verdict = cursor.check(batch(1L, 3L, 1L, 2L, 3L))
        assertThat(verdict.ackTo).isEqualTo(4L)
        cursor.commit(verdict.ackTo)
        assertThat(cursor.planResume(ringLast = 10L)).isEqualTo(EventCursor.ResumePlan(4L, ringReset = false))
    }

    @Test
    fun uncommittedBatchIsAskedForAgain() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        cursor.check(batch(1L, 3L, 1L, 2L, 3L))
        assertThat(cursor.planResume(ringLast = 3L).fromSeq).isEqualTo(0L)
    }

    @Test
    fun ringThatEndsBeforeTheResumePointIsAReset() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 99L)
        assertThat(cursor.nextSeq).isEqualTo(100L)
        assertThat(cursor.planResume(ringLast = 5L)).isEqualTo(EventCursor.ResumePlan(0L, ringReset = true))
    }

    @Test
    fun emptyRingAfterEventsIsAReset() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        assertThat(cursor.planResume(ringLast = null)).isEqualTo(EventCursor.ResumePlan(0L, ringReset = true))
    }

    @Test
    fun emptyRingWithoutEarlierEventsIsNoReset() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        assertThat(cursor.planResume(ringLast = null)).isEqualTo(EventCursor.ResumePlan(0L, ringReset = false))
    }

    @Test
    fun ringLastJustBeforeTheResumePointIsNoReset() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        assertThat(cursor.planResume(ringLast = 9L)).isEqualTo(EventCursor.ResumePlan(10L, ringReset = false))
    }

    @Test
    fun batchBeforeTheResumePointIsADuplicate() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        val verdict = cursor.check(batch(5L, 9L, 5L, 9L))
        assertThat(verdict.events).isEmpty()
        assertThat(verdict.ackTo).isNull()
        assertThat(cursor.duplicateBatches).isEqualTo(1L)
    }

    @Test
    fun overlappingBatchIsHandedOnAndCounted() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        val verdict = cursor.check(batch(8L, 12L, 8L, 12L))
        assertThat(verdict.events).hasSize(2)
        assertThat(verdict.ackTo).isEqualTo(13L)
        assertThat(cursor.overlappingBatches).isEqualTo(1L)
    }

    @Test
    fun skipWithMarkerIsExplainedAndSkipWithoutMarkerIsCounted() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        val withMarker = cursor.check(batch(20L, 21L, 20L, 21L, marker = true))
        cursor.commit(withMarker.ackTo)
        assertThat(cursor.gapMarkers).isEqualTo(1L)
        assertThat(cursor.unexplainedSkippedSeqs).isEqualTo(0L)
        val withoutMarker = cursor.check(batch(25L, 25L, 25L))
        cursor.commit(withoutMarker.ackTo)
        assertThat(cursor.unexplainedSkippedSeqs).isEqualTo(3L)
    }

    @Test
    fun laterFirstNumberAfterFromZeroIsNoSkip() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        cursor.check(batch(7L, 8L, 7L, 8L))
        assertThat(cursor.unexplainedSkippedSeqs).isEqualTo(0L)
    }

    @Test
    fun markerOnlyBatchIsHandedOnWithoutMovingTheCursor() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        val verdict = cursor.check(batch(null, null, marker = true))
        assertThat(verdict.events).hasSize(1)
        assertThat(verdict.ackTo).isNull()
        assertThat(cursor.gapMarkers).isEqualTo(1L)
    }

    @Test
    fun dropsOnlyBatchCountsTheDrops() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        val verdict = cursor.check(batch(null, null, dropped = -1))
        assertThat(verdict.events).isEmpty()
        // The proto field is unsigned: -1 is 4294967295.
        assertThat(cursor.droppedByBridge).isEqualTo(4_294_967_295L)
    }

    @Test
    fun invalidRangesAreProtocolErrors() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = null)
        assertThat(cursor.check(batch(1L, null, 1L)).problem).isNotNull()
        assertThat(cursor.check(batch(5L, 4L, 5L)).problem).isNotNull()
        assertThat(cursor.check(batch(-2L, 3L, 3L)).problem).isNotNull()
        assertThat(cursor.check(batch(1L, Long.MAX_VALUE, 1L)).problem).isNotNull()
        assertThat(cursor.nextSeq).isEqualTo(0L)
    }

    @Test
    fun restoredResumePointIsUsedOnTheFirstPlan() {
        val cursor = EventCursor()
        cursor.restore(20L)
        assertThat(cursor.planResume(ringLast = 30L)).isEqualTo(EventCursor.ResumePlan(20L, ringReset = false))
    }

    @Test
    fun restoreIsIgnoredWhenNegativeOrLate() {
        val cursor = EventCursor()
        cursor.restore(-5L)
        assertThat(cursor.nextSeq).isNull()
        cursor.planResume(ringLast = 9L)
        cursor.restore(3L)
        assertThat(cursor.nextSeq).isEqualTo(10L)
    }

    @Test
    fun commitNeverMovesBack() {
        val cursor = EventCursor()
        cursor.planResume(ringLast = 9L)
        cursor.commit(5L)
        assertThat(cursor.nextSeq).isEqualTo(10L)
        cursor.commit(null)
        assertThat(cursor.nextSeq).isEqualTo(10L)
    }
}
