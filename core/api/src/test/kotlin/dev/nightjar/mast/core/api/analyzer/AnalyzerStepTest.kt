package dev.nightjar.mast.core.api.analyzer

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.testFinding
import org.junit.Test

class AnalyzerStepTest {

    @Test
    fun equalityComparesStateBytesNotArrayIdentity() {
        val finding = testFinding()
        val a = AnalyzerStep(byteArrayOf(1, 2, 3), listOf(finding))
        val b = AnalyzerStep(byteArrayOf(1, 2, 3), listOf(finding))

        assertThat(a).isEqualTo(b)
        assertThat(a.hashCode()).isEqualTo(b.hashCode())
        assertThat(a).isNotEqualTo(AnalyzerStep(byteArrayOf(1, 2, 4), listOf(finding)))
        assertThat(a).isNotEqualTo(AnalyzerStep(byteArrayOf(1, 2, 3), emptyList()))
    }

    @Test
    fun unchangedKeepsStateAndHasNoFindings() {
        val step = AnalyzerStep.unchanged(byteArrayOf(9))

        assertThat(step.state).isEqualTo(byteArrayOf(9))
        assertThat(step.findings).isEmpty()
        assertThat(AnalyzerStep(byteArrayOf(9))).isEqualTo(step)
    }

    @Test
    fun emptyStateIsAllowedAndToStringHidesBytes() {
        val step = AnalyzerStep(ByteArray(0))

        assertThat(step).isEqualTo(AnalyzerStep.unchanged(ByteArray(0)))
        assertThat(step.toString()).contains("0 bytes")
    }
}
