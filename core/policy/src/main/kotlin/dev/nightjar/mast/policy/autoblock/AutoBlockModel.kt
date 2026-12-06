package dev.nightjar.mast.policy.autoblock

import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One automatic block: the app marked [cellKey] as untrusted from evidence and wants the phone to
 * avoid it.
 *
 * @property cellKey the tower, in the canonical cell key text form.
 * @property areaKey the area where the app made the mark, or null when it knew no area then.
 * @property setAtMs when the app made the mark, in UTC epoch milliseconds.
 */
data class AppBlock(
    val cellKey: String,
    val areaKey: AreaKey?,
    val setAtMs: Long,
)

/** The phase of the watch that follows the registration of one SIM after a block. */
@Serializable
enum class BlockPhase {
    /** The block is made. The SIM has not registered on another tower yet. */
    @SerialName("pending")
    PENDING,

    /** The SIM registered on another tower. The block stays until the user removes the mark. */
    @SerialName("held")
    HELD,
}

/**
 * The watch of one SIM on one automatic block.
 *
 * @property sim the SIM index, 0 or more.
 * @property cellKey the blocked tower.
 * @property phase the phase of the watch.
 * @property applied true when the block was applied on the phone. A watch that is not applied never
 *   lifts the block: a loss of service then has another cause.
 */
@Serializable
data class BlockWatch(
    @SerialName("sim") val sim: Int,
    @SerialName("cell") val cellKey: String,
    @SerialName("phase") val phase: BlockPhase = BlockPhase.PENDING,
    @SerialName("applied") val applied: Boolean = false,
)

/** Why the app stopped blocking a tower in an area. */
@Serializable
enum class SuppressionReason {
    /** The SIM reported no service before it registered on another tower. */
    @SerialName("no_service")
    NO_SERVICE_LIFT,

    /** The user ran Restore everything. */
    @SerialName("restore_everything")
    RESTORE_EVERYTHING,
}

/**
 * A tower that the app never blocks again in one area. The user can still block it by hand.
 *
 * @property cellKey the tower.
 * @property area the text form of the area (see [AreaKey]), or null when the area was not known.
 *   A null area matches every area: an unknown place never lets the app block the tower.
 * @property atMs when the app stopped the block, in UTC epoch milliseconds.
 * @property reason why the app stopped the block.
 */
@Serializable
data class BlockSuppression(
    @SerialName("cell") val cellKey: String,
    @SerialName("area") val area: String?,
    @SerialName("at") val atMs: Long,
    @SerialName("reason") val reason: SuppressionReason,
)

/**
 * What the app keeps between two runs: the watches of the blocks that are in force, and the towers
 * that the app never blocks again.
 */
@Serializable
data class AutoBlockLedgerState(
    @SerialName("watches") val watches: List<BlockWatch> = emptyList(),
    @SerialName("suppressions") val suppressions: List<BlockSuppression> = emptyList(),
)

/** The saved state of the automatic block. The coordinator is the only user and calls it in order. */
interface AutoBlockLedger {
    /** The saved state. A missing or unreadable store reads as empty. It never throws, except on cancellation. */
    suspend fun load(): AutoBlockLedgerState

    /** Saves [state]. Returns false when it cannot be written. It never throws, except on cancellation. */
    suspend fun save(state: AutoBlockLedgerState): Boolean

    companion object {
        /** A ledger that keeps nothing. */
        val NONE: AutoBlockLedger = object : AutoBlockLedger {
            override suspend fun load(): AutoBlockLedgerState = AutoBlockLedgerState()

            override suspend fun save(state: AutoBlockLedgerState): Boolean = true
        }
    }
}

/**
 * The messages to the user about an automatic block. The app shows them. Every call may repeat for
 * the same SIM: the app replaces the earlier message of that SIM.
 */
interface AutoBlockNotices {
    /** The phone now avoids the tower [cellKey] on [sim]. */
    fun blocked(sim: SimSlot, cellKey: String)

    /** The app lifted the block of [cellKey] on [sim] because no other tower has service here. */
    fun lifted(sim: SimSlot, cellKey: String)

    /** The block of [cellKey] on [sim] did not apply. The app does not try again. */
    fun failed(sim: SimSlot, cellKey: String)
}

/** Tells whether the block is in force on a SIM now. */
fun interface AppliedBlockProbe {
    /** True when the block is applied on [sim], false when it is not, null when it cannot be read. */
    suspend fun isApplied(sim: SimSlot): Boolean?

    companion object {
        /** A probe that cannot read. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of a fun interface
        // inside its own companion.
        val NONE: AppliedBlockProbe = object : AppliedBlockProbe {
            override suspend fun isApplied(sim: SimSlot): Boolean? = null
        }
    }
}
