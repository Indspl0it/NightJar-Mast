package dev.nightjar.mast.backend.aosp.carrier

/**
 * The last carrier configuration of one SIM slot, in privacy-safe text ([CarrierConfigDiff]).
 *
 * @property carrierId The carrier ID of the framework, or null when it was not known.
 * @property values The text of each key: flags and numbers as they are, other values as a short
 *   hash. Never a raw text value.
 */
public data class CarrierConfigBaseline(val carrierId: Int?, val values: Map<String, String>)

/**
 * Keeps the carrier configuration baselines between app runs, so that the first change after a
 * start is compared too. The app binds it to its private storage. Keys are logical slot indexes,
 * counted from zero.
 *
 * Both functions may block and may throw. The collector calls them on the I/O dispatcher. When
 * [load] fails, the collector starts with no baseline. When [save] fails, the collector keeps the
 * baselines in memory and saves again after the next change.
 */
public interface CarrierConfigBaselineStore {
    public fun load(): Map<Int, CarrierConfigBaseline>

    public fun save(baselines: Map<Int, CarrierConfigBaseline>)

    public companion object {
        /** A store that keeps nothing: every app start begins with no baseline. */
        public val NONE: CarrierConfigBaselineStore = object : CarrierConfigBaselineStore {
            override fun load(): Map<Int, CarrierConfigBaseline> = emptyMap()

            override fun save(baselines: Map<Int, CarrierConfigBaseline>) = Unit
        }
    }
}
