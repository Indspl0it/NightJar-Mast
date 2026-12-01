package dev.nightjar.mast.core.api.model.detection

import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState

/**
 * Whether the phone learned that 2G is normal for the serving network at the current place.
 *
 * Each value serialises as its lower snake_case ID.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class TwoGPresence(public val id: String) {
    /** The phone learned that this network uses 2G at this place. */
    @SerialName("two_g_normal_here")
    TWO_G_NORMAL_HERE("two_g_normal_here"),

    /** The phone has no proof that this network uses 2G at this place. */
    @SerialName("not_learned")
    NOT_LEARNED("not_learned"),
    ;

    public companion object {
        /** Returns the state with this stored [id], or null when no state has it. */
        public fun fromId(id: String): TwoGPresence? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The ciphering and integrity algorithms that the network and the phone agreed on.
 *
 * Null means "not known". A null [cipher] never means "no ciphering": the network turning
 * ciphering off is a known value, for example `CIPHER_ALG_EEA0` or `CIPHER_ALG_A5_0`.
 *
 * @property cipher the ciphering algorithm, or null when it is not known.
 * @property integrity the integrity algorithm, or null when it is not known.
 *
 * @since apiLevel 1
 */
public data class NegotiatedAlgorithms(
    public val cipher: CipherAlg?,
    public val integrity: IntegrityAlg?,
) {
    init {
        requireKnown(cipher, "cipher")
        requireKnown(integrity, "integrity")
    }
}

/**
 * The last reject that the network sent to this SIM.
 *
 * @property cause the reject cause value as the network sent it.
 * @property isProtected true when the reject message had integrity protection.
 * @property procedure the procedure that the network rejected, or null when it is not known.
 * @property tsElapsedNs the time of the reject, in nanoseconds of elapsed real time since boot.
 *
 * @since apiLevel 1
 */
public data class LastReject(
    public val cause: Int,
    public val isProtected: Boolean,
    public val procedure: RejectReceived.Procedure?,
    public val tsElapsedNs: Long,
) {
    init {
        requireKnown(procedure, "procedure")
    }
}

/**
 * The recent disconnections of this SIM from the network.
 *
 * @property lastLongDisconnectEndNs the end of the last long disconnection, in nanoseconds of
 *   elapsed real time since boot, or null when there was none since boot.
 * @property lastLongDisconnectDurationNs the length of that disconnection, or null when there
 *   was none.
 * @property disconnectsLastHour how many disconnections started in the last hour.
 *
 * @since apiLevel 1
 */
public data class DisconnectionHistory(
    public val lastLongDisconnectEndNs: Long?,
    public val lastLongDisconnectDurationNs: Long?,
    public val disconnectsLastHour: Int,
)

/**
 * What the phone knows about the current place from its own history.
 *
 * @property cellDaysSeen on how many separate days the phone used the serving cell.
 * @property familiarArea true when the phone knows this area from its own history.
 * @property familiarWifiInRange true when a familiar Wi-Fi network is in range.
 *
 * @since apiLevel 1
 */
public data class Familiarity(
    public val cellDaysSeen: Int,
    public val familiarArea: Boolean,
    public val familiarWifiInRange: Boolean,
)

/**
 * A short view of the other SIM, for analyzers that compare the two SIMs.
 *
 * A null value means "not known", as in [SimContext].
 *
 * @since apiLevel 1
 */
public data class SimContextSummary(
    public val sim: SimSlot,
    public val servingPlmn: Plmn?,
    public val netType: NetType?,
    public val cellKey: CellKey?,
    public val securityState: SecurityState?,
    public val registrationState: RegistrationState.State?,
    public val roaming: Boolean,
) {
    init {
        require(!sim.isDevice) { "A SIM summary is about one SIM slot, not the device." }
        requireKnown(netType, "netType")
        requireKnown(securityState, "securityState")
        requireKnown(registrationState, "registrationState")
    }
}

/**
 * The current radio context of one SIM, as analyzers read it.
 *
 * A value that the phone does not know is null. A contract enum field is never its
 * `*_UNSPECIFIED` value: map that value to null with [knownOrNull]. For the algorithms, null is
 * "not known" and never "no ciphering" (see [NegotiatedAlgorithms]).
 *
 * @property sim the SIM slot.
 * @property homePlmn the home network of the SIM. It never leaves the device.
 * @property servingPlmn the network that serves the SIM now.
 * @property netType the current network type, or null when it is not known.
 * @property cellKey the serving cell.
 * @property tac the tracking area code (LTE, NR) or location area code (GSM, UMTS).
 * @property arfcn the channel number of the serving cell.
 * @property band the band name of the serving cell, for example "n78" or "B3".
 * @property rsrpDbm the reference signal received power, in dBm.
 * @property sinrDb the signal to interference and noise ratio, in dB.
 * @property roaming true when the SIM is roaming.
 * @property countryMcc the mobile country code of the country the phone is in.
 * @property twoGPresence whether 2G is normal for the serving network at this place.
 * @property securityState the security state of the current connection, or null when it is not
 *   known.
 * @property algorithms the negotiated ciphering and integrity algorithms.
 * @property registrationState the registration state, or null when it is not known.
 * @property lastReject the last reject from the network, or null when there was none.
 * @property disconnectionHistory the recent disconnections of this SIM.
 * @property familiarity what the phone knows about this place from its own history.
 * @property otherSim a short view of the other SIM, or null when the phone has one active SIM.
 * @property suspectCells the cells of the open tower incidents of this SIM (at most
 *   [MAX_SUSPECT_CELLS]), or null when the open incidents are not known (for example before the
 *   incident list has loaded). An empty set means no open tower incident names a cell. Read only:
 *   analyzers never change incidents through it. Added after apiLevel 1, with a default, so
 *   existing callers keep working.
 * @property callActivity the call state of the phone at this step, from the one call context of
 *   the app ([CallActivity]). It covers every SIM: an emergency call on one SIM is an emergency
 *   call for the lanes of both. The scheduler sets it for every step; a caller outside the
 *   scheduler that does not know it leaves the default, idle. Added after apiLevel 1, with a
 *   default, so existing callers keep working.
 *
 * @since apiLevel 1
 */
public data class SimContext(
    public val sim: SimSlot,
    @property:NeverExport @field:NeverExport public val homePlmn: Plmn?,
    public val servingPlmn: Plmn?,
    public val netType: NetType?,
    public val cellKey: CellKey?,
    public val tac: Long?,
    public val arfcn: Int?,
    public val band: String?,
    public val rsrpDbm: Int?,
    public val sinrDb: Double?,
    public val roaming: Boolean,
    public val countryMcc: String?,
    public val twoGPresence: TwoGPresence,
    public val securityState: SecurityState?,
    public val algorithms: NegotiatedAlgorithms,
    public val registrationState: RegistrationState.State?,
    public val lastReject: LastReject?,
    public val disconnectionHistory: DisconnectionHistory,
    public val familiarity: Familiarity,
    public val otherSim: SimContextSummary?,
    public val suspectCells: Set<CellKey>? = null,
    public val callActivity: CallActivity = CallActivity.IDLE,
) {
    init {
        require(!sim.isDevice) { "A SIM context is about one SIM slot, not the device." }
        require(otherSim == null || otherSim.sim != sim) { "The other SIM cannot be the same slot." }
        require(suspectCells == null || suspectCells.size <= MAX_SUSPECT_CELLS) { "At most $MAX_SUSPECT_CELLS suspect cells." }
        requireKnown(netType, "netType")
        requireKnown(securityState, "securityState")
        requireKnown(registrationState, "registrationState")
    }

    public companion object {
        /** The most suspect cells a context carries. */
        public const val MAX_SUSPECT_CELLS: Int = 32
    }
}
