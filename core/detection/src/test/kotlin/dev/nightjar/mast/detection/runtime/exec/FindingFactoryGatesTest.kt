package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.compile.CompileFixtures
import org.junit.Test

/** The gates that the finding factory checks for each reason, and what it tells the gate checker. */
class FindingFactoryGatesTest {

    /** Fires every gate that it is asked for and keeps the last call. */
    private class FiringChecker : GateChecker {
        var asked: List<GateId>? = null
        var subject: FindingSubject? = null

        override fun check(gates: List<GateId>, sim: SimSlot, context: GuardContext): List<GateResult> =
            error("The factory must call the form with the finding subject.")

        override fun check(
            gates: List<GateId>,
            sim: SimSlot,
            context: GuardContext,
            subject: FindingSubject,
        ): List<GateResult> {
            asked = gates
            this.subject = subject
            return gates.map { GateResult(it, fired = true, explanationKey = "fired", evidence = emptyMap()) }
        }
    }

    private fun withSignalGates(gates: String): String = CompileFixtures.replaceLine(
        CompileFixtures.SIGNATURE,
        "incident_type:",
        "incident_type: ENCRYPTION_OFF\nsignals:\n" +
            "  - { key: null_cipher_selected, raw: HIGH, class: STRONG, incident_type: ENCRYPTION_OFF, gates: $gates }",
    )

    @Test
    fun `a reason whose signal entry lists no gates is never checked against the descriptor gates`() {
        val checker = FiringChecker()
        val analyzer = CompileFixtures.compiled(withSignalGates("[]"))
        val finding = pipeline(listOf(analyzer), factory = FindingFactory(gates = checker))
            .onEvents(listOf(securityMode(1, SECOND))).findings.single()
        assertThat(finding.gatesEvaluated).isEmpty()
        assertThat(checker.asked).isNull()
    }

    @Test
    fun `a reason with its own gate list is checked against that list only`() {
        val checker = FiringChecker()
        val analyzer = CompileFixtures.compiled(withSignalGates("[attach_window]"))
        val finding = pipeline(listOf(analyzer), factory = FindingFactory(gates = checker))
            .onEvents(listOf(securityMode(1, SECOND))).findings.single()
        assertThat(checker.asked).containsExactly(GateId.ATTACH_WINDOW)
        assertThat(finding.gatesEvaluated.map { it.id }).containsExactly(GateId.ATTACH_WINDOW)
    }

    @Test
    fun `a reason with no signal entry uses the descriptor gates`() {
        val checker = FiringChecker()
        val finding = pipeline(listOf(Analyzers.nullCipher), factory = FindingFactory(gates = checker))
            .onEvents(listOf(securityMode(1, SECOND))).findings.single()
        assertThat(checker.asked).containsExactly(GateId.ROAMING_FOREIGN_PLMN)
        assertThat(finding.gatesEvaluated.map { it.id }).containsExactly(GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `the gate checker gets the finding time, tags and cluster`() {
        val checker = FiringChecker()
        val labels = FindingLabels { _, _ -> FindingLabel("null_cipher", "cipher.null", listOf("cipher")) }
        val finding = pipeline(listOf(Analyzers.nullCipher), factory = FindingFactory(labels, checker))
            .onEvents(listOf(securityMode(1, 3 * SECOND))).findings.single()
        val subject = checker.subject
        assertThat(subject).isNotNull()
        assertThat(subject?.atElapsedNs).isEqualTo(finding.tsElapsedNs)
        assertThat(subject?.tags).containsExactly("cipher")
        assertThat(subject?.clusterKey).isEqualTo(finding.clusterKey)
    }

    @Test
    fun `the gate checker gets the finding reason, for the witness rules`() {
        val checker = FiringChecker()
        val finding = pipeline(listOf(Analyzers.nullCipher), factory = FindingFactory(gates = checker))
            .onEvents(listOf(securityMode(1, 3 * SECOND))).findings.single()
        assertThat(checker.subject?.reason).isEqualTo(finding.reason)
        assertThat(finding.reason).isNotEmpty()
    }

    @Test
    fun `a Kotlin analyzer finding passes its reason to the gate checker`() {
        val checker = FiringChecker()
        val made = pipeline(listOf(Analyzers.nullCipher)).onEvents(listOf(securityMode(1, 3 * SECOND))).findings.single()
        val descriptor = Analyzers.nullCipher.descriptor
        FindingFactory(gates = checker).normalize(descriptor, made, made.sim, GuardContext.NOTHING_KNOWN)
        assertThat(checker.subject?.reason).isEqualTo(made.reason)
    }
}
