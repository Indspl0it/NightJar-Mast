package dev.nightjar.mast.enforcement.snapshot

/** What is known about the stock value of one setting. */
enum class StockState {
    /** The setting had this value. */
    VALUE,

    /** The setting or the file did not exist. */
    ABSENT,

    /** The read failed or timed out. Only an item in this state can be filled in later. */
    UNKNOWN,
}

/** Where the stock value of an item came from. */
enum class StockProvenance {
    /** Read from the phone. */
    LIVE,

    /** Taken from a prior value that the journal already held. */
    JOURNAL,
}

/**
 * The stock value of one setting, or one value that the app sends for it.
 *
 * @property key the target name in text form, for example [StockKeys.AIRPLANE].
 * @property value the value in text form. Empty unless [state] is [StockState.VALUE].
 * @property reason a short machine-readable reason for [StockState.UNKNOWN].
 */
data class StockItem(
    val key: String,
    val state: StockState,
    val value: String = "",
    val provenance: StockProvenance = StockProvenance.LIVE,
    val reason: String = "",
) {
    companion object {
        /** An item that had [value]. */
        fun value(key: String, value: String): StockItem = StockItem(key, StockState.VALUE, value)

        /** An item that did not exist. */
        fun absent(key: String): StockItem = StockItem(key, StockState.ABSENT)

        /** An item that could not be read, with the short [reason]. */
        fun unknown(key: String, reason: String): StockItem = StockItem(key, StockState.UNKNOWN, reason = reason)
    }
}

/**
 * The names of the settings that the app supplies to the stock snapshot.
 *
 * A setting that the root helper changes has the name that its journal record already uses (the
 * target of the revert record), so that the bridge can match a snapshot item with its record. The
 * names that the app records for the first time have a plain name, and the SIM slot goes in the
 * message (the scope of a begin, or the slot of a record), not in the name.
 */
object StockKeys {
    /** Airplane mode: `0` or `1`. Not tied to a SIM. */
    const val AIRPLANE: String = "airplane"

    /** The start of every name of a setting that the root helper changes. */
    const val ROOT_BINDER_PREFIX: String = "rootbinder"

    /** The allowed network types of the SIM in [slot] for [reasonCode]: the mask as hex. */
    fun nettype(reasonCode: Int, slot: Int): String = "$ROOT_BINDER_PREFIX:nettype:$reasonCode:$slot"

    /** An on/off telephony setting: per SIM when [slot] is set, else for the phone. */
    fun toggle(code: Int, slot: Int?): String = "$ROOT_BINDER_PREFIX:toggle:$code:${slot ?: "all"}"

    /** The GNSS lock override of the SIM in [slot]: `0` to `3`, absent when the carrier configuration has none. */
    fun gpsLock(slot: Int): String = "$ROOT_BINDER_PREFIX:gpslock:$slot"

    /** The state of a package for user 0: `enabled` or `disabled`, absent when the package is not on the phone. */
    fun packageState(pkg: String): String = "package:$pkg"

    /** A system setting of [namespace] (`system`, `secure` or `global`): its text, absent when it does not exist. */
    fun setting(namespace: String, key: String): String = "setting:$namespace:$key"
}

/** The scope of one snapshot run. */
enum class SnapshotScope {
    /** Settings that belong to the phone. */
    GLOBAL,

    /** Settings that belong to the SIM in one slot. */
    SIM,
}

/** The state of the snapshot that the bridge keeps. */
enum class SnapshotState {
    /** No snapshot exists. */
    NONE,

    /** Every item is known. */
    SEALED,

    /** Some items are unknown. NightJar changes still apply. */
    SEALED_PARTIAL,

    /** Both generations failed their hash check. */
    DAMAGED,

    /** The snapshot has a higher schema than this bridge knows. */
    NEWER_SCHEMA,
}

/** How the snapshot came to be. */
enum class SnapshotOrigin {
    /** The bridge did not say. */
    UNKNOWN,

    /** The first launch on this phone. */
    FRESH,

    /** An earlier install left the state folder and this install found it. */
    CARRIED_OVER,

    /** An earlier install left changes but no state folder. Some items may not be stock. */
    AFTER_EARLIER_INSTALL,

    /** An install from before the snapshot existed. */
    UPGRADED,
}

/**
 * What the bridge says about the snapshot.
 *
 * @property generation the counter of the current generation.
 * @property unknownKeys the items that are still unknown.
 * @property simKeyPrefixes the first 4 hex digits of each SIM key, for display. The full key never
 *   leaves the bridge.
 * @property openJournalEntries the number of journal entries that are still open.
 */
data class SnapshotReport(
    val state: SnapshotState,
    val origin: SnapshotOrigin,
    val generation: Long,
    val unknownKeys: Set<String>,
    val simKeyPrefixes: List<String>,
    val openJournalEntries: Int,
) {
    /** True when an earlier install left changes that this install should tell the user about. */
    val leftoverFromEarlierInstall: Boolean
        get() = origin == SnapshotOrigin.AFTER_EARLIER_INSTALL
}
