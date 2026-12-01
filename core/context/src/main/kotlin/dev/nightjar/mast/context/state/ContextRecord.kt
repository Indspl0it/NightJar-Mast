package dev.nightjar.mast.context.state

import dev.nightjar.mast.core.api.model.detection.DisconnectionHistory
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.LastReject
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState

/** What made the phone attach to the network again. The attach-window gate reads it. */
enum class AttachTrigger {
    /** The app saw the first event after a boot. */
    BOOT,

    /** Airplane mode went off, or the radio went on. */
    AIRPLANE_OFF,

    /** A SIM or an eSIM profile became active. */
    SIM_INSERTED,

    /** The modem started again after a crash or a stop. */
    MODEM_RESTART,
}

/** Who made a change of the allowed network types. */
enum class OwnChangeSource {
    /** The user changed the preferred-network setting. */
    USER,

    /** A NightJar protective action changed the allowed network types. */
    NIGHTJAR,
}

/**
 * One change of the allowed network types that the user or NightJar made. Analyzers use it to
 * ignore a network type change that the phone itself caused.
 */
data class OwnNetTypeChange(val atNs: Long, val source: OwnChangeSource)

/**
 * One disconnection of the SIM from the network.
 *
 * @property startNs when the SIM lost registration.
 * @property endNs when the SIM registered again, or null while it is still disconnected.
 */
data class Disconnect(val startNs: Long, val endNs: Long?) {
    /** The length of a finished disconnection, or null while it continues. */
    val durationNs: Long?
        get() = endNs?.let { (it - startNs).coerceAtLeast(0L) }
}

/** One signal sample of the serving cell. */
data class SignalSample(val atNs: Long, val rsrpDbm: Int, val netType: NetType)

/** The layer and network type of one set of negotiated algorithms. */
data class AlgorithmKey(val layer: Layer, val netType: NetType)

/** Integrity protection of the last reject. Null in [RejectInfo] means unknown. */
enum class RejectProtection { PROTECTED, UNPROTECTED }

/**
 * The last reject that the network sent.
 *
 * @property cause the reject cause, or null when it is not known (cause value 0).
 * @property protection the integrity protection, or null when it is not known.
 * @property procedure the rejected procedure, or null when it is not known.
 */
data class RejectInfo(
    val cause: Int?,
    val protection: RejectProtection?,
    val procedure: RejectReceived.Procedure?,
    val atNs: Long,
)

/**
 * The context record of one SIM: everything the context service knows about the radio situation
 * of that SIM. The reducers in [ContextReducer] keep it up to date from normalized events.
 *
 * A null value means unknown. Every value carries the time it was set, so that a value from a
 * restored snapshot or an old value reads as stale. [homePlmn] is kept in memory only: it is never
 * in a [ContextSnapshot] and never leaves the device.
 *
 * @property sim the SIM slot. Never the device slot.
 * @property homePlmn the home network of the SIM. Memory only.
 * @property algorithms the negotiated algorithms for each layer and network type.
 * @property disconnects the disconnections of the last hour, oldest first. The last entry has no
 *   end while the SIM is still disconnected.
 * @property droppedDisconnects how many old disconnections were dropped to keep the list bounded.
 * @property lastLongDisconnect the last finished disconnection of at least
 *   [ContextTiming.LONG_DISCONNECT_NS]. It stays after it leaves the one-hour list.
 * @property signalHistory serving-cell signal samples of the last 10 minutes, oldest first.
 * @property lastHighNetTypeLossNs when the SIM last went from 4G or 5G to an older type or to no
 *   service.
 * @property ownNetTypeChanges changes of the allowed network types that the user or NightJar made
 *   in the last 10 minutes, oldest first.
 * @property lastAttachTrigger the last event that makes the phone attach again.
 * @property suspectCells the cells of the open tower incidents of this SIM, or null when the open
 *   incidents are not known. Memory only, like [homePlmn]: it is never in a [ContextSnapshot],
 *   and the incident list sets it again after a start. It does not age, because the incident list
 *   sets it again on every change.
 * @property lastEventNs the time of the last event that changed this record.
 */
data class ContextRecord(
    val sim: SimSlot,
    val homePlmn: Plmn? = null,
    val servingPlmn: Stamped<Plmn>? = null,
    val netType: Stamped<NetType>? = null,
    val cellKey: Stamped<CellKey>? = null,
    val tac: Stamped<Long>? = null,
    val arfcn: Stamped<Int>? = null,
    val band: Stamped<String>? = null,
    val rsrpDbm: Stamped<Int>? = null,
    val sinrDb: Stamped<Double>? = null,
    val roaming: Stamped<Boolean>? = null,
    val countryMcc: Stamped<String>? = null,
    val twoGPresence: Stamped<TwoGPresence>? = null,
    val securityState: Stamped<SecurityState>? = null,
    val algorithms: Map<AlgorithmKey, Stamped<NegotiatedAlgorithms>> = emptyMap(),
    val registrationState: Stamped<RegistrationState.State>? = null,
    val lastReject: RejectInfo? = null,
    val disconnects: List<Disconnect> = emptyList(),
    val droppedDisconnects: Long = 0L,
    val lastLongDisconnect: Disconnect? = null,
    val familiarity: Stamped<Familiarity>? = null,
    val signalHistory: List<SignalSample> = emptyList(),
    val lastHighNetTypeLossNs: Long? = null,
    val ownNetTypeChanges: List<OwnNetTypeChange> = emptyList(),
    val lastAttachTrigger: Stamped<AttachTrigger>? = null,
    val lastEventNs: Long? = null,
    val suspectCells: Set<CellKey>? = null,
) {
    init {
        require(!sim.isDevice) { "A context record is about one SIM slot, not the device." }
        require(netType?.value != NetType.NET_TYPE_UNSPECIFIED) { "An unknown network type is null." }
        require(securityState?.value != SecurityState.SECURITY_STATE_UNSPECIFIED) {
            "An unknown security state is null."
        }
        require(registrationState?.value != RegistrationState.State.STATE_UNSPECIFIED) {
            "An unknown registration state is null."
        }
    }

    /** True while the SIM is disconnected: the last disconnection has no end. */
    val disconnected: Boolean
        get() = disconnects.lastOrNull()?.endNs == null && disconnects.isNotEmpty()

    /** The negotiated algorithms for [layer] on the current network type, or null when not known. */
    fun algorithmsFor(layer: Layer, nowNs: Long): NegotiatedAlgorithms? {
        val type = netType.freshOrNull(nowNs) ?: return null
        return algorithms[AlgorithmKey(layer, type)].freshOrNull(nowNs)
    }

    /**
     * True when the user or NightJar changed the allowed network types within [windowNs] before
     * [nowNs]. A change with a time after [nowNs] counts too, because the clocks of two sources
     * can differ a little.
     */
    fun selfInducedNetTypeChange(windowNs: Long, nowNs: Long): Boolean =
        ownNetTypeChanges.any { nowNs - it.atNs <= windowNs }

    /** The disconnection history at [nowNs], in the form analyzers read. */
    fun disconnectionHistory(nowNs: Long): DisconnectionHistory = DisconnectionHistory(
        lastLongDisconnectEndNs = lastLongDisconnect?.endNs,
        lastLongDisconnectDurationNs = lastLongDisconnect?.durationNs,
        disconnectsLastHour = disconnects.count { nowNs - it.startNs <= ContextTiming.DISCONNECT_WINDOW_NS },
    )

    /**
     * The short view of this SIM for the other SIM's context. Stale values read as unknown.
     */
    fun summary(nowNs: Long): SimContextSummary = SimContextSummary(
        sim = sim,
        servingPlmn = servingPlmn.freshOrNull(nowNs),
        netType = netType.freshOrNull(nowNs),
        cellKey = cellKey.freshOrNull(nowNs),
        securityState = securityState.freshOrNull(nowNs),
        registrationState = registrationState.freshOrNull(nowNs),
        roaming = roaming.freshOrNull(nowNs) == true,
    )

    /**
     * The context in the form analyzers read, at [nowNs].
     *
     * Stale values read as unknown (null). Unknown familiarity reads as "not familiar", and an unknown 2G presence reads as
     * [TwoGPresence.NOT_LEARNED], so an unknown value never removes a warning.
     *
     * @param other the record of the other SIM, or null when the phone has one active SIM.
     */
    fun toSimContext(nowNs: Long, other: ContextRecord? = null): SimContext {
        val algorithmsNow = algorithmsFor(Layer.LAYER_AS, nowNs)
            ?: algorithmsFor(Layer.LAYER_NAS, nowNs)
            ?: algorithmsFor(Layer.LAYER_GSM_RR, nowNs)
            ?: NegotiatedAlgorithms(cipher = null, integrity = null)
        return SimContext(
            sim = sim,
            homePlmn = homePlmn,
            servingPlmn = servingPlmn.freshOrNull(nowNs),
            netType = netType.freshOrNull(nowNs),
            cellKey = cellKey.freshOrNull(nowNs),
            tac = tac.freshOrNull(nowNs),
            arfcn = arfcn.freshOrNull(nowNs),
            band = band.freshOrNull(nowNs),
            rsrpDbm = rsrpDbm.freshOrNull(nowNs),
            sinrDb = sinrDb.freshOrNull(nowNs),
            roaming = roaming.freshOrNull(nowNs) == true,
            countryMcc = countryMcc.freshOrNull(nowNs),
            twoGPresence = twoGPresence.freshOrNull(nowNs) ?: TwoGPresence.NOT_LEARNED,
            securityState = securityState.freshOrNull(nowNs),
            algorithms = algorithmsNow,
            registrationState = registrationState.freshOrNull(nowNs),
            lastReject = lastReject?.let { reject ->
                LastReject(
                    cause = reject.cause ?: 0,
                    isProtected = reject.protection == RejectProtection.PROTECTED,
                    procedure = reject.procedure,
                    tsElapsedNs = reject.atNs,
                )
            },
            disconnectionHistory = disconnectionHistory(nowNs),
            familiarity = familiarity.freshOrNull(nowNs) ?: UNKNOWN_FAMILIARITY,
            otherSim = other?.takeIf { it.sim != sim }?.summary(nowNs),
            suspectCells = suspectCells,
        )
    }

    private companion object {
        /** Unknown familiarity reads as "not familiar", so it never removes a warning. */
        val UNKNOWN_FAMILIARITY = Familiarity(cellDaysSeen = 0, familiarArea = false, familiarWifiInRange = false)
    }
}
