package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.dsl.GuardContext
import org.junit.Test

/** Which event the finding factory records as the trigger of a finding. */
class FindingFactorySourceEventTest {

    private val factory = FindingFactory()
    private val descriptor = Analyzers.nullCipher.descriptor

    /** A real finding of the null cipher analyzer, made from the event with sequence number 1. */
    private fun made(): Finding =
        pipeline(listOf(Analyzers.nullCipher)).onEvents(listOf(securityMode(1, SECOND))).findings.single()

    private fun normalized(finding: Finding, eventSeq: Long?): Finding {
        val event = eventSeq?.let { securityMode(it, 2 * SECOND) }
        val outcome = factory.normalize(descriptor, finding, finding.sim, GuardContext.NOTHING_KNOWN, event)
        return (outcome as FindingOutcome.Made).finding
    }

    @Test
    fun `a declarative finding names the event it fired on`() {
        val finding = made()
        assertThat(finding.evidenceSeqs).contains(1L)
        assertThat(finding.sourceEventSeq).isEqualTo(1L)
    }

    @Test
    fun `a finding carries the source and backend of its trigger event`() {
        val event = securityMode(1, SECOND)
        val declarative = made()
        assertThat(declarative.sourceEventSource).isEqualTo(event.source.value)
        assertThat(declarative.sourceEventBackend).isEqualTo(event.backend)

        val kotlinFinding = declarative.copy(sourceEventSeq = null, sourceEventSource = null, sourceEventBackend = null)
        val other = securityMode(1, 2 * SECOND)
        val result = normalized(kotlinFinding, eventSeq = 1L)
        assertThat(result.sourceEventSource).isEqualTo(other.source.value)
        assertThat(result.sourceEventBackend).isEqualTo(other.backend)
    }

    @Test
    fun `a finding without a trigger carries no source or backend`() {
        val finding = made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = null)
        val result = normalized(finding, eventSeq = 9L)
        assertThat(result.sourceEventSource).isNull()
        assertThat(result.sourceEventBackend).isNull()
    }

    @Test
    fun `a Kotlin finding that lists the current event names it as its trigger`() {
        val finding = made().copy(evidenceSeqs = listOf(3L, 5L), sourceEventSeq = null)
        assertThat(normalized(finding, eventSeq = 5L).sourceEventSeq).isEqualTo(5L)
    }

    @Test
    fun `a window that closes when an unrelated event arrives has no trigger`() {
        // The window holds events 3 and 4; event 9 only arrives at the moment the window closes.
        val windowClose = made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = null)
        assertThat(normalized(windowClose, eventSeq = 9L).sourceEventSeq).isNull()
    }

    @Test
    fun `a window-close finding and another detector firing on the same unrelated event name different triggers`() {
        val windowClose = normalized(made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = null), eventSeq = 9L)
        val firedOnEvent = normalized(made().copy(evidenceSeqs = listOf(9L), sourceEventSeq = null), eventSeq = 9L)
        // Only the second names event 9, so the correlator never counts the two as one signal.
        assertThat(windowClose.sourceEventSeq).isNull()
        assertThat(firedOnEvent.sourceEventSeq).isEqualTo(9L)
    }

    @Test
    fun `a timer step has no trigger`() {
        val finding = made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = null)
        assertThat(normalized(finding, eventSeq = null).sourceEventSeq).isNull()
    }

    @Test
    fun `an analyzer-named trigger counts only when the finding lists it as evidence`() {
        val listed = made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = 4L)
        assertThat(normalized(listed, eventSeq = 9L).sourceEventSeq).isEqualTo(4L)
        val notListed = made().copy(evidenceSeqs = listOf(3L, 4L), sourceEventSeq = 7L)
        assertThat(normalized(notListed, eventSeq = 9L).sourceEventSeq).isNull()
    }
}
