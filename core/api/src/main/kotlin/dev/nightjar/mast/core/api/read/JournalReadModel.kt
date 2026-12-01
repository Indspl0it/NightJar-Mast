package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow

/**
 * Reads what NightJar has changed on the phone, in the words of the Protect, Status, Timeline and
 * Incident screens: what is applied now, what radio the phone allows now, and the change log.
 *
 * This interface only reads. It differs from [JournalReader], which returns raw journal rows.
 * Every function emits the current value first, then a new value each time the journal or the
 * read-back changes.
 *
 * @since apiLevel 1
 */
public interface JournalReadModel {

    /**
     * Emits one row for each live change, newest first, at most [ReadLimits.MAX_ITEMS] of them.
     * A change is live when it is applied, held, failed or paused and no later change has put the
     * old value back.
     *
     * @since apiLevel 1
     */
    public fun appliedNow(): Flow<List<AppliedRow>>

    /**
     * Emits the radio that each SIM allows now, as read back from the phone.
     *
     * @since apiLevel 1
     */
    public fun allowedNow(): Flow<AllowedNow>

    /**
     * Emits the change log: the newest changes first, at most [limit] of them (capped by
     * [ReadLimits.items]).
     *
     * @throws IllegalArgumentException when [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun changeLog(limit: Int): Flow<ChangeLog>

    /**
     * Emits the changes that happened inside [span], oldest first, at most
     * [ReadLimits.MAX_ITEMS] of them (the oldest). The Timeline uses this for its change events.
     *
     * @since apiLevel 1
     */
    public fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>>

    /**
     * Emits the last changes of one feature, newest first, at most [limit] of them (capped by
     * [ReadLimits.items]). The shield sheet uses this for its "last changes" block.
     *
     * @throws IllegalArgumentException when [featureId] is blank or [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>>
}

/**
 * The state of one live change.
 *
 * @since apiLevel 1
 */
public enum class AppliedState {
    /** The change is on the phone and a read-back confirmed it. */
    APPLIED,

    /** The change waits for something. [AppliedRow.heldReason] says what. */
    HELD,

    /** The change did not apply. [AppliedRow.failureReason] says why. */
    FAILED,

    /** The phone changed the value back after NightJar applied it. The user can resume. */
    PAUSED,
}

/**
 * What a held change waits for.
 *
 * @since apiLevel 1
 */
public enum class HeldReason {
    /** A call is active. NightJar changes nothing during a call. */
    CALL_ACTIVE,

    /** The change needs the hook module, and the hook is not connected yet. */
    WAITING_FOR_HOOK,

    /** The change takes effect only after a modem restart. */
    NEEDS_MODEM_RESTART,
}

/**
 * One live change, as the Protect screen lists it under "Applied now".
 *
 * @property featureId The ID of the feature descriptor.
 * @property sim The SIM that the change is for, or null when it is for all SIMs.
 * @property state The state of the change.
 * @property sinceMs When the change began, in UTC epoch milliseconds.
 * @property readbackMs When a read-back last confirmed the value, in UTC epoch milliseconds. Set
 *   when [state] is [AppliedState.APPLIED]. Can be set in the other states too.
 * @property heldReason What the change waits for. Set only when [state] is [AppliedState.HELD].
 * @property failureReason The journal reason code of the failure. Set only when [state] is
 *   [AppliedState.FAILED]. The screen turns the code into words.
 * @property txnId The journal transaction behind the row, or null when the row has none.
 * @since apiLevel 1
 */
public data class AppliedRow(
    public val featureId: String,
    public val sim: SimSlot? = null,
    public val state: AppliedState,
    public val sinceMs: Long,
    public val readbackMs: Long? = null,
    public val heldReason: HeldReason? = null,
    public val failureReason: String? = null,
    public val txnId: TxnId? = null,
) {
    init {
        require(featureId.isNotBlank()) { "An applied row needs a feature ID." }
        require(sim == null || !sim.isDevice) { "Use a null SIM for a change for all SIMs." }
        require(sinceMs >= 0) { "A time cannot be negative: $sinceMs" }
        require(readbackMs == null || readbackMs >= 0) { "A time cannot be negative: $readbackMs" }
        require(state != AppliedState.APPLIED || readbackMs != null) { "An applied change has a read-back time." }
        require((state == AppliedState.HELD) == (heldReason != null)) { "Only a held change has a held reason." }
        require((state == AppliedState.FAILED) == (failureReason != null)) { "Only a failed change has a reason." }
        require(failureReason == null || failureReason.isNotBlank()) { "A failure reason cannot be blank." }
    }
}

/**
 * The radio generations in the allowed-radio matrix.
 *
 * @since apiLevel 1
 */
public enum class RadioGeneration {
    /** 5G. */
    G5,

    /** 4G. */
    G4,

    /** 3G. */
    G3,

    /** 2G. */
    G2,
}

/**
 * Whether the phone allows one thing now.
 *
 * @since apiLevel 1
 */
public enum class AllowState {
    /** The phone allows it. */
    ALLOWED,

    /** The phone does not allow it. */
    BLOCKED,

    /** NightJar cannot read it from this phone. This is neutral, not a fault. */
    UNKNOWN,
}

/**
 * The Wi-Fi calling mode.
 *
 * @since apiLevel 1
 */
public enum class WifiCallingMode {
    /** Wi-Fi calling follows the level (Watch, Guard or Lockdown). */
    FOLLOW_LEVEL,

    /** Wi-Fi calling works only on a familiar Wi-Fi network. */
    FAMILIAR_ONLY,

    /** Wi-Fi calling works on every network. */
    EVERY_NETWORK,

    /** Wi-Fi calling is off on every network. */
    OFF,
}

/**
 * The radio that one SIM allows now. One row of the allowed-radio matrix.
 *
 * @property sim The SIM.
 * @property generations The state of each radio generation, each generation at most once.
 * @property requireEncryption True when the SIM refuses an unencrypted connection, false when it does
 *   not, or null when NightJar cannot read it from this phone.
 * @property wifiCalling The Wi-Fi calling mode, or null when NightJar cannot read it.
 * @since apiLevel 1
 */
public data class AllowedRow(
    public val sim: SimSlot,
    public val generations: Map<RadioGeneration, AllowState>,
    public val requireEncryption: Boolean? = null,
    public val wifiCalling: WifiCallingMode? = null,
) {
    init {
        require(!sim.isDevice) { "An allowed-radio row belongs to one SIM." }
    }

    /**
     * The state of one generation. [AllowState.UNKNOWN] when the row does not list it.
     *
     * @since apiLevel 1
     */
    public fun stateOf(generation: RadioGeneration): AllowState = generations[generation] ?: AllowState.UNKNOWN
}

/**
 * The allowed-radio matrix: what every protection together lets each SIM use.
 *
 * @property rows One row for each SIM, each SIM at most once.
 * @property avoidedCells How many untrusted cells NightJar avoids now.
 * @property checkedMs When the matrix was last read back, in UTC epoch milliseconds, or null when
 *   it has not been read back yet.
 * @since apiLevel 1
 */
public data class AllowedNow(
    public val rows: List<AllowedRow>,
    public val avoidedCells: Int = 0,
    public val checkedMs: Long? = null,
) {
    init {
        require(rows.map { it.sim }.toSet().size == rows.size) { "Each SIM appears once." }
        require(avoidedCells >= 0) { "A count cannot be negative: $avoidedCells" }
        require(checkedMs == null || checkedMs >= 0) { "A time cannot be negative: $checkedMs" }
    }
}

/**
 * Who or what started a change.
 *
 * @since apiLevel 1
 */
public enum class ChangeSource {
    /** The user changed it. */
    YOU,

    /** The protection level set it. */
    LEVEL,

    /** A rule set it: a place, the schedule or Wi-Fi calling. */
    RULE,

    /** An attack response set it. */
    ATTACK,
}

/**
 * How a logged change ended.
 *
 * @since apiLevel 1
 */
public enum class ChangeOutcome {
    /** A read-back confirmed the new value. */
    READ_BACK,

    /** The change waits. See [ChangeEntry.heldReason]. */
    HELD,

    /** The change did not apply. See [ChangeEntry.failureReason]. */
    FAILED,
}

/**
 * One change in the change log, on the Timeline and in a shield's last changes.
 *
 * @property atMs When the change began, in UTC epoch milliseconds.
 * @property featureId The ID of the feature descriptor, or the level key for a level change.
 * @property sim The SIM, or null for all SIMs.
 * @property fromValue The value key before the change, or null when NightJar did not save it.
 * @property toValue The value key after the change.
 * @property source Who or what started the change.
 * @property sourceDetail A short name for the source, such as the rule name. Null when none.
 * @property outcome How the change ended.
 * @property readbackMs When the read-back confirmed the value. Set when [outcome] is
 *   [ChangeOutcome.READ_BACK].
 * @property heldReason What the change waits for. Set only when [outcome] is [ChangeOutcome.HELD].
 * @property failureReason The journal reason code. Set only when [outcome] is [ChangeOutcome.FAILED].
 * @property txnId The journal transaction behind the entry, or null.
 * @since apiLevel 1
 */
public data class ChangeEntry(
    public val atMs: Long,
    public val featureId: String,
    public val sim: SimSlot? = null,
    public val fromValue: String? = null,
    public val toValue: String,
    public val source: ChangeSource,
    public val sourceDetail: String? = null,
    public val outcome: ChangeOutcome,
    public val readbackMs: Long? = null,
    public val heldReason: HeldReason? = null,
    public val failureReason: String? = null,
    public val txnId: TxnId? = null,
) {
    init {
        require(atMs >= 0) { "A time cannot be negative: $atMs" }
        require(featureId.isNotBlank()) { "A change needs a feature ID." }
        require(sim == null || !sim.isDevice) { "Use a null SIM for a change for all SIMs." }
        require(toValue.isNotBlank()) { "A change needs a new value." }
        require(sourceDetail == null || sourceDetail.isNotBlank()) { "A source detail cannot be blank." }
        require(readbackMs == null || readbackMs >= 0) { "A time cannot be negative: $readbackMs" }
        require((outcome == ChangeOutcome.READ_BACK) == (readbackMs != null)) {
            "Only a change that was read back has a read-back time."
        }
        require((outcome == ChangeOutcome.HELD) == (heldReason != null)) { "Only a held change has a held reason." }
        require((outcome == ChangeOutcome.FAILED) == (failureReason != null)) {
            "Only a failed change has a reason."
        }
    }
}

/**
 * The change log.
 *
 * @property entries The changes, newest first.
 * @property revertibleCount How many live changes Restore everything puts back.
 * @property keptLimit How many changes the log keeps at most.
 * @since apiLevel 1
 */
public data class ChangeLog(
    public val entries: List<ChangeEntry>,
    public val revertibleCount: Int = 0,
    public val keptLimit: Int = DEFAULT_KEPT_LIMIT,
) {
    init {
        entries.zipWithNext().forEach { (a, b) ->
            require(a.atMs >= b.atMs) { "Change log entries must be newest first." }
        }
        require(revertibleCount >= 0) { "A count cannot be negative: $revertibleCount" }
        require(keptLimit >= 1) { "A log keeps at least 1 change: $keptLimit" }
    }

    /**
     * The number of changes that the user made.
     *
     * @since apiLevel 1
     */
    public val byYouCount: Int
        get() = entries.count { it.source == ChangeSource.YOU }

    public companion object {
        /**
         * The number of changes that the log keeps by default.
         *
         * @since apiLevel 1
         */
        public const val DEFAULT_KEPT_LIMIT: Int = 200
    }
}
