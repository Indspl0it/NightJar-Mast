package dev.nightjar.mast.core.api.analyzer

import dev.nightjar.mast.core.api.model.detection.Finding

/**
 * The result of one analyzer step: the new serialised state and the findings.
 *
 * Equality compares the state bytes, not the array identity. The runtime owns the state array
 * after the step returns. The analyzer must not change it later.
 *
 * @property state The new serialised state.
 * @property findings The findings of this step, in the order the analyzer made them. Empty when
 *   the step found nothing.
 * @since apiLevel 1
 */
public data class AnalyzerStep(
    public val state: ByteArray,
    public val findings: List<Finding> = emptyList(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnalyzerStep) return false
        return state.contentEquals(other.state) && findings == other.findings
    }

    override fun hashCode(): Int = 31 * state.contentHashCode() + findings.hashCode()

    override fun toString(): String = "AnalyzerStep(state=${state.size} bytes, findings=$findings)"

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns a step that keeps [state] and has no findings.
         *
         * @since apiLevel 1
         */
        public fun unchanged(state: ByteArray): AnalyzerStep = AnalyzerStep(state, emptyList())
    }
}
