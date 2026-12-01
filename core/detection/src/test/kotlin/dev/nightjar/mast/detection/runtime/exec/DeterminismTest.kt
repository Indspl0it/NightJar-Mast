package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.runtime.compile.CompileFixtures
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/** The same events, context snapshots and saved states give byte-identical findings. */
class DeterminismTest {

    private val script: List<NormalizedEvent> = listOf(
        registration(1, 0),
        securityMode(2, SECOND),
        registration(3, 2 * SECOND),
        registration(4, 3 * SECOND),
        unknownBody(5, 4 * SECOND),
        identityRequest(6, 20 * SECOND),
        securityMode(7, 21 * SECOND),
        identityRequest(8, 22 * SECOND),
        servingCell(9, 23 * SECOND),
        registration(10, 24 * SECOND),
        identityRequest(11, 25 * SECOND),
    )

    private fun analyzers() = listOf(
        Analyzers.identity,
        Analyzers.nullCipher,
        CompileFixtures.compiled(CompileFixtures.TIMERS),
    )

    /** Runs the script in batches of [batchSize] with a tick after each batch. */
    private fun run(batchSize: Int, saved: Map<String, AnalyzerState> = emptyMap()): List<Finding> {
        val p = pipeline(analyzers(), contexts = ScriptedContexts(simContext = simContext()))
        p.importStates(saved)
        val findings = ArrayList<Finding>()
        for (batch in script.chunked(batchSize)) {
            findings += p.onEvents(batch).findings
            findings += p.onTick(batch.last().ts_elapsed_ns).findings
        }
        findings += p.onTick(200 * SECOND).findings
        return findings
    }

    private fun bytes(findings: List<Finding>): ByteArray = findings.joinToString("\n").toByteArray(Charsets.UTF_8)

    @Test
    fun `two runs give byte-identical findings`() {
        val first = run(batchSize = 3)
        val second = run(batchSize = 3)
        assertThat(first).isNotEmpty()
        assertThat(bytes(second)).isEqualTo(bytes(first))
    }

    @Test
    fun `the batch size does not change the findings`() {
        assertThat(bytes(run(batchSize = 1))).isEqualTo(bytes(run(batchSize = 64)))
    }

    @Test
    fun `the same saved states give the same findings`() {
        val p = pipeline(analyzers(), contexts = ScriptedContexts(simContext = simContext()))
        p.onEvents(listOf(registration(100, 0)))
        val saved = p.exportStates()
        assertThat(bytes(run(batchSize = 2, saved = saved))).isEqualTo(bytes(run(batchSize = 2, saved = saved)))
    }

    @Test
    fun `the script makes the documented findings`() {
        // The identity requests come after security and are for the IMSI, so the identity
        // analyzer makes no finding. The watchdog fires at 80 s, 140 s and 200 s on the last tick.
        val findings = run(batchSize = 4)
        assertThat(findings.map { "${it.analyzerId}:${it.reason}:${it.evidenceSeqs}" }).containsExactly(
            "null_cipher:null_cipher_selected:[2]",
            "timer_sequence:three_events:[1, 2, 3, 4]",
            "timer_sequence:late_request:[1, 2, 3, 4, 6]",
            "null_cipher:null_cipher_selected:[7]",
            "timer_sequence:watchdog:[1, 2, 3, 4, 6, 7, 8, 10, 11]",
            "timer_sequence:watchdog:[1, 2, 3, 4, 6, 7, 8, 10, 11]",
            "timer_sequence:watchdog:[1, 2, 3, 4, 6, 7, 8, 10, 11]",
        ).inOrder()
        assertThat(findings.takeLast(3).map { it.tsElapsedNs })
            .containsExactly(80 * SECOND, 140 * SECOND, 200 * SECOND)
            .inOrder()
    }
}
