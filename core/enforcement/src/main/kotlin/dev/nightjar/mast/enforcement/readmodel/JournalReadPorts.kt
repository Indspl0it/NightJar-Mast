package dev.nightjar.mast.enforcement.readmodel

import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow

/**
 * One change that waits for something. The journal has no record of it when the change never
 * started (for example it waits for the hook), so the port gives the time too.
 *
 * @property featureId The ID of the feature descriptor.
 * @property sim The SIM, or null when the wait is for the feature on every SIM.
 * @property reason What the change waits for.
 * @property sinceMs When the wait began, in UTC epoch milliseconds.
 */
data class HeldChange(
    val featureId: String,
    val sim: SimSlot?,
    val reason: HeldReason,
    val sinceMs: Long,
) {
    init {
        require(featureId.isNotBlank()) { "A held change needs a feature ID." }
        require(sinceMs >= 0) { "A time cannot be negative: $sinceMs" }
    }
}

/**
 * One change that the phone put back after NightJar applied it. NightJar stopped setting it until
 * the user resumes.
 *
 * @property featureId The ID of the feature descriptor.
 * @property sim The SIM, or null for every SIM.
 * @property sinceMs When the pause began, in UTC epoch milliseconds.
 */
data class PausedChange(
    val featureId: String,
    val sim: SimSlot?,
    val sinceMs: Long,
) {
    init {
        require(featureId.isNotBlank()) { "A paused change needs a feature ID." }
        require(sinceMs >= 0) { "A time cannot be negative: $sinceMs" }
    }
}

/**
 * What the journal alone cannot tell: which changes wait, which are paused, whether a call is
 * active and when the modem last started.
 *
 * @property held The changes that wait. A SIM with no entry for a feature is not held.
 * @property paused The changes that the phone put back.
 * @property callActive True while a call is active on any SIM. A change that started then waits.
 * @property modemStartedMs When the modem last started, in UTC epoch milliseconds, or null when
 *   NightJar does not know. Unknown never holds a change: it is neutral.
 * @property restartRequired The IDs of the features whose change takes effect only after a modem
 *   restart.
 * @property modemRestored The IDs of the features whose value the modem put back at its start. Their change
 *   can never hold, so it is a failure, not a wait for a restart.
 */
data class JournalContext(
    val held: List<HeldChange> = emptyList(),
    val paused: List<PausedChange> = emptyList(),
    val callActive: Boolean = false,
    val modemStartedMs: Long? = null,
    val restartRequired: Set<String> = emptySet(),
    val modemRestored: Set<String> = emptySet(),
)

/**
 * The source of the [JournalContext]. The flow emits the current value first, then a new value at
 * each change. It runs no timer.
 */
fun interface JournalContextSource {
    /** The context, newest value last. */
    fun context(): Flow<JournalContext>
}

/**
 * What one SIM allows now, as read back from the phone. Each field is null when the read failed or
 * the phone has no such setting: unknown is neutral, never a fault.
 *
 * @property sim The SIM.
 * @property generations The radio generations that the phone allows. Null when the mask could
 *   not be read. A generation that is not in the set is blocked.
 * @property unknownGenerations The generations whose state could not be read although the mask was
 *   read, for example 2G when the "enable 2G" reason cannot be read. They show as unknown.
 * @property requireEncryption True when the SIM refuses an unencrypted connection.
 * @property wifiCalling The Wi-Fi calling mode of the phone.
 */
data class SimReadback(
    val sim: SimSlot,
    val generations: Set<RadioGeneration>? = null,
    val unknownGenerations: Set<RadioGeneration> = emptySet(),
    val requireEncryption: Boolean? = null,
    val wifiCalling: WifiCallingMode? = null,
) {
    init {
        require(!sim.isDevice) { "A read-back belongs to one SIM." }
    }
}

/**
 * The read-back of the radio settings. The app implements it on the root binder and the actions.
 */
interface RadioReadback {
    /** The SIMs that the phone has now. */
    suspend fun sims(): List<SimSlot>

    /** Reads what [sim] allows now. It never throws for a normal failure: it returns null fields. */
    suspend fun read(sim: SimSlot): SimReadback

    /**
     * Emits when something that changes the read-back happened and the phone must be read again,
     * for example a modem restart or a SIM change. It runs no timer. The journal changes already
     * trigger a read, so this flow carries only the other events.
     */
    val changes: Flow<Unit>
}
