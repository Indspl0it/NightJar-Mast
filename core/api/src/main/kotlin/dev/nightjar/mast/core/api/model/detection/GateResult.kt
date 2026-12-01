package dev.nightjar.mast.core.api.model.detection

/**
 * The result of one gate check for one finding.
 *
 * @property id the gate.
 * @property fired true when the gate condition held.
 * @property explanationKey the key of the text that explains the gate result to the user, for
 *   example in the "Could it be harmless?" line. It is not user text.
 * @property evidence named values that support the result, for example `reason` to `days_used`
 *   and `days_seen` to `4`. Values never hold subscriber identifiers.
 *
 * @since apiLevel 1
 */
public data class GateResult(
    public val id: GateId,
    public val fired: Boolean,
    public val explanationKey: String,
    public val evidence: Map<String, String>,
) {
    init {
        require(explanationKey.isNotBlank()) { "A gate result needs an explanation key: $id" }
    }
}
