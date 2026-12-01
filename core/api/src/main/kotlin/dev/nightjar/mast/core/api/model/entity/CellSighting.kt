package dev.nightjar.mast.core.api.model.entity

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One time that the phone saw a cell.
 *
 * @property tsMs When the phone saw the cell, in UTC epoch milliseconds.
 * @property sim The SIM slot that saw the cell, or null when no SIM is known.
 * @property cellKey The cell, in the canonical text form that [CellKeys] defines.
 * @property role Whether the cell was the serving cell or a neighbour.
 * @property rsrp The received power in dBm, or null when not known.
 * @property lat The latitude of the phone's own position fix, or null without a fix.
 * @property lon The longitude of the phone's own position fix, or null without a fix.
 * @property accM The accuracy of the position fix in metres, or null without a fix.
 * @since apiLevel 1
 */
public data class CellSighting(
    public val tsMs: Long,
    public val sim: SimSlot?,
    public val cellKey: String,
    public val role: CellRole,
    public val rsrp: Double? = null,
    public val lat: Double? = null,
    public val lon: Double? = null,
    public val accM: Double? = null,
) {
    init {
        require(CellKeys.isValid(cellKey)) { "A cell sighting needs a canonical cell key." }
        require((lat == null) == (lon == null)) { "A position fix needs both latitude and longitude." }
    }
}

/**
 * The role of a cell when the phone saw it.
 *
 * @property key The stable lower-case key that the store writes for this role.
 * @since apiLevel 1
 */
public enum class CellRole(public val key: String) {
    /** The phone was camped on the cell. */
    SERVING("serving"),

    /** The phone measured the cell as a neighbour. */
    NEIGHBOUR("neighbour"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the role for a stored [key], or null if no role has that key.
         *
         * @since apiLevel 1
         */
        public fun fromKey(key: String): CellRole? = entries.firstOrNull { it.key == key }
    }
}
