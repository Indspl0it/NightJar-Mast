package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.dal.api.model.Plmn
import kotlinx.coroutines.flow.Flow

/** Whether a SIM slot holds an active SIM card or eSIM profile. */
internal enum class CardPresence {
    /** A card or an enabled eSIM profile is in the slot, also when it is locked or faulty. */
    PRESENT,

    /** The slot is empty, or no eSIM profile is enabled in it. */
    ABSENT,

    /**
     * Not known at this moment: the card is still loading, the modem restarts, airplane mode
     * powers the card down, or the framework gives contradictory answers. The collector keeps the
     * last known state of the slot and sends no event.
     */
    UNKNOWN,
}

/**
 * What the framework reports for one SIM slot at one moment.
 *
 * It holds the raw ICCID, so it never leaves this package and is never logged. [toString] hides the
 * ICCID. [slot] is the logical SIM slot index, counted from zero.
 */
internal data class SimSlotReading(
    val slot: Int,
    val presence: CardPresence,
    val subscriptionId: Int?,
    val iccid: String?,
    val esim: Boolean,
    val homePlmn: Plmn?,
) {
    override fun toString(): String =
        "SimSlotReading(slot=$slot, presence=$presence, subscriptionId=$subscriptionId, " +
            "iccid=${if (iccid.isNullOrEmpty()) "none" else "hidden"}, esim=$esim, homePlmn=$homePlmn)"
}

/** The result of one read of all SIM slots. */
internal sealed interface SimRead {
    /**
     * One reading per logical slot of the active modem configuration. Empty without telephony.
     *
     * [confirmedSlotCount] is the slot count that the last multi-SIM configuration change
     * reported, or null when no such change was seen. Only this value confirms that a slot went
     * away: a slot that is missing from one reading for any other reason keeps its state.
     */
    data class Slots(val slots: List<SimSlotReading>, val confirmedSlotCount: Int? = null) : SimRead

    /** The app does not hold the phone-state permission. */
    data object PermissionDenied : SimRead

    /** The read did not complete. [reason] never contains an identifier. */
    data class Failed(val reason: String) : SimRead
}

/** One element of [SimStateSource.changes]. */
internal enum class SimTrigger {
    /** The framework reports a possible SIM change. Read all slots again. */
    CHANGE,

    /**
     * Neither the subscription listener nor the broadcast receiver could register, so no change
     * will ever be reported. Sent once, at the start of the collection.
     */
    UNAVAILABLE,
}

/** Framework access for the SIM-change collector. Tests use a fake. */
internal interface SimStateSource {
    /**
     * One element each time the framework reports a possible SIM change. Elements carry no slot
     * data: the collector reads all slots again after each one. The flow registers its listeners
     * when it is collected and removes them when the collection ends.
     */
    fun changes(): Flow<SimTrigger>

    /** Reads all slots now. It blocks, so call it on a background dispatcher. */
    fun read(): SimRead
}
