package dev.nightjar.mast.oem.oplus.ril

import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NetType
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The result of one RIL primitive. */
sealed interface RilResult {
    /**
     * The service ran the method and answered with [resultCode]. 0 is success. A read gives its
     * [value] (for example the scene state), or null when the answer held none.
     */
    data class Done(val resultCode: Int, val value: Int? = null) : RilResult {
        /** True when the service reports success. */
        val succeeded: Boolean get() = resultCode == 0
    }

    /** A check in the app stopped the call. Nothing was sent. */
    data class Refused(val reason: RilRefusal, val detail: String) : RilResult

    /** The arguments are not valid for the method. Nothing was sent. */
    data class Invalid(val reason: String) : RilResult

    /** The hook did not send the call. Nothing reached the modem. */
    data class NotSent(val reason: String) : RilResult

    /**
     * The call may have reached the modem, but no result code came back: no answer in time, an
     * exception, or a failure after the send. The caller treats the change as possibly applied
     * and keeps its journal transaction open for the revert.
     */
    data class Uncertain(val detail: String) : RilResult
}

/** Why the app refused a RIL primitive. */
enum class RilRefusal {
    /** The method name is not on the allow-list. */
    NOT_ALLOW_LISTED,

    /** The call has no journal transaction (value 0). */
    NO_TXN,

    /** The capability of the method is not available now. */
    CAPABILITY_UNAVAILABLE,
}

/**
 * The OPLUS cell type codes of `ISubsysRadio`. `com.oplus.subsys` maps the Android LTE network
 * type to 1 and the Android NR network type to 2 before it calls `setBarCellOpt` and
 * `resetBarCell`. The lock methods use the same codes. Other network types have no code.
 */
object OplusNetCode {
    const val LTE: Int = 1
    const val NR: Int = 2

    /** The code of [netType], or null when the service has no code for it. */
    fun of(netType: NetType): Int? = when (netType) {
        NetType.NET_TYPE_LTE -> LTE
        NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> NR
        else -> null
    }
}

/**
 * The lock request of [OplusRilPrimitives.lockCellAndBand]. [scs], [band], [lockMode] and
 * [enforce] are passed to the modem as given. Their exact meaning needs a lab phone.
 *
 * @property netType The network type of the cell: LTE or NR.
 * @property arfcn The EARFCN or NR-ARFCN.
 * @property pci The physical cell id.
 * @property scs The subcarrier spacing code (NR), 0 for LTE.
 * @property band The band number, 0 or more.
 * @property lockMode The vendor lock mode, 0 or more.
 * @property enforce The vendor enforce flag.
 * @property enableGsm1900 True to enable the GSM 1900 band in the lock.
 */
data class LockCellRequest(
    val netType: NetType,
    val arfcn: Int,
    val pci: Int,
    val scs: Int = 0,
    val band: Int = 0,
    val lockMode: Int = 0,
    val enforce: Boolean = false,
    val enableGsm1900: Boolean = false,
)

/**
 * The OPLUS RIL primitives: cell bar and cell lock through the LSPosed hook's privileged call
 * into `com.oplus.subsys`.
 *
 * Every call goes through [invoke], which takes the `ISubsysRadio` method by name and checks it
 * against [SubsysRadioAllowList]. A name off the allow-list is refused
 * and nothing is sent. No binder transaction code and no OEM RIL request number is used.
 *
 * Checks, in this order, and nothing is sent when one fails:
 * 1. The method name (allow-list), then the arguments belong to the method.
 * 2. The journal transaction is not 0. Every request carries it.
 * 3. The SIM slot has a service (slot 0 or 1) and the arguments are in range.
 * 4. A forward change (bar, lock) needs its capability to be available. It never waits for a call.
 * 5. A revert (reset bar, unlock, scene exit) skips step 4. A read (scene state) checks only the capability: it changes nothing.
 *
 * The send runs in [NonCancellable] with [timeout], so a cancelled caller cannot stop a call half
 * way. Cancellation before the send sends nothing.
 *
 * Bar and lock are not persistent modem writes: they live in the modem state until reset, unlock
 * or a modem restart. Device semantics (bar time unit, lock mode values) need a lab phone.
 *
 * @property channel The privileged call of the hook.
 * @property capabilities The capability registry.
 * @property timeout The longest wait for the hook's answer. Positive and finite.
 */
class OplusRilPrimitives(
    private val channel: SubsysRadioChannel,
    private val capabilities: CapabilityRegistry,
    private val timeout: Duration = DEFAULT_TIMEOUT,
) {
    init {
        require(timeout.isPositive() && timeout.isFinite()) { "The timeout must be positive and finite: $timeout" }
    }

    /**
     * Bars the cell ([netType], [pci], [arfcn]) on [sim]. The call has no duration: the radio HAL
     * keeps its own bar time, and the bar also ends at [resetBarCell] or a modem restart.
     */
    suspend fun barCell(sim: SimSlot, netType: NetType, pci: Int, arfcn: Int, txn: TxnId): RilResult {
        val netCode = OplusNetCode.of(netType) ?: return RilResult.Invalid(NET_TYPE_NOT_SUPPORTED)
        val args = SubsysRadioArgs.BarCell(netCode, pci, arfcn)
        return invoke(SubsysRadioMethod.SET_BAR_CELL_OPT.methodName, sim, args, txn)
    }

    /** Removes the bar of the cell ([netType], [pci], [arfcn]) on [sim]. The revert passes the barred cell. */
    suspend fun resetBarCell(sim: SimSlot, netType: NetType, pci: Int, arfcn: Int, txn: TxnId): RilResult {
        val netCode = OplusNetCode.of(netType) ?: return RilResult.Invalid(NET_TYPE_NOT_SUPPORTED)
        val args = SubsysRadioArgs.ResetBarCell(netCode, arfcn, pci)
        return invoke(SubsysRadioMethod.RESET_BAR_CELL.methodName, sim, args, txn)
    }

    /** Locks [sim] to the cell and band of [request]. */
    suspend fun lockCellAndBand(sim: SimSlot, request: LockCellRequest, txn: TxnId): RilResult {
        val netCode = OplusNetCode.of(request.netType) ?: return RilResult.Invalid(NET_TYPE_NOT_SUPPORTED)
        val args = SubsysRadioArgs.LockCell(
            netCode = netCode,
            arfcn = request.arfcn,
            pci = request.pci,
            scs = request.scs,
            band = request.band,
            enableGsm1900 = if (request.enableGsm1900) 1 else 0,
            lockMode = request.lockMode,
            enforce = request.enforce,
        )
        return invoke(SubsysRadioMethod.LOCK_CELL_AND_BAND.methodName, sim, args, txn)
    }

    /** Removes the cell and band lock of [netType] on [sim]. */
    suspend fun unlockCellAndBand(sim: SimSlot, netType: NetType, txn: TxnId): RilResult {
        val netCode = OplusNetCode.of(netType) ?: return RilResult.Invalid(NET_TYPE_NOT_SUPPORTED)
        return invoke(SubsysRadioMethod.UNLOCK_CELL_AND_BAND.methodName, sim, SubsysRadioArgs.UnlockCell(netCode), txn)
    }

    /**
     * Enters ([OplusScenes.ENTER]) or exits ([OplusScenes.EXIT]) the modem scene [sceneId] on [sim].
     * Enter is a forward change. Exit is a revert. Neither waits for a call.
     */
    suspend fun sendSceneMode(sim: SimSlot, sceneId: Int, mode: Int, txn: TxnId): RilResult =
        invoke(SubsysRadioMethod.SEND_SCENE_MODE.methodName, sim, SubsysRadioArgs.SceneMode(sceneId, mode), txn)

    /**
     * Reads the state of the modem scene [sceneId] on [sim]: [RilResult.Done] with the scene state
     * as its value. A read changes nothing, so it never waits for a call. It
     * carries the fixed read transaction [READ_TXN], because no journal transaction belongs to it.
     */
    suspend fun readSceneMode(sim: SimSlot, sceneId: Int): RilResult =
        invoke(SubsysRadioMethod.GET_SCENE_MODE.methodName, sim, SubsysRadioArgs.SceneState(sceneId), READ_TXN)

    /**
     * Calls the `ISubsysRadio` method [methodName] with [args] on [sim]. See the class description
     * for the checks. Never throws for bad input.
     */
    suspend fun invoke(methodName: String, sim: SimSlot, args: SubsysRadioArgs, txn: TxnId): RilResult {
        val method = when (val check = SubsysRadioAllowList.check(methodName)) {
            is MethodCheck.Allowed -> check.method
            MethodCheck.NotAllowed ->
                return RilResult.Refused(RilRefusal.NOT_ALLOW_LISTED, "the method is not on the allow-list")
        }
        if (args.method != method) return RilResult.Invalid("arguments_do_not_match_method")
        if (txn.value == 0L) return RilResult.Refused(RilRefusal.NO_TXN, "the journal transaction is not valid")
        val service = SubsysRadioRequest.SERVICES.getOrNull(sim.index)
            ?: return RilResult.Invalid("sim_slot_not_supported")
        invalidReason(args)?.let { return RilResult.Invalid(it) }
        if (method.isRead || !args.isRevert) capabilityRefusal(method.capability)?.let { return it }
        return send(SubsysRadioRequest(methodName = method.methodName, service = service, args = args, txn = txn))
    }

    private fun capabilityRefusal(id: CapabilityId): RilResult.Refused? {
        val availability = capabilities.availabilityOf(id)
            ?: return RilResult.Refused(RilRefusal.CAPABILITY_UNAVAILABLE, "unknown_capability")
        if (availability.status == AvailabilityStatus.AVAILABLE) return null
        return RilResult.Refused(RilRefusal.CAPABILITY_UNAVAILABLE, availability.reasonKey)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun send(request: SubsysRadioRequest): RilResult = withContext(NonCancellable) {
        val reply = try {
            withTimeoutOrNull(timeout) { channel.call(request) }
        } catch (e: CancellationException) {
            return@withContext RilResult.Uncertain("the call was cancelled after it started: ${e::class.simpleName}")
        } catch (e: Exception) {
            // The message is not kept: framework messages can hold device data.
            return@withContext RilResult.Uncertain("the call threw ${e::class.simpleName}")
        }
        when (reply) {
            null -> RilResult.Uncertain("no answer within $timeout")
            is SubsysRadioReply.Answered -> RilResult.Done(reply.resultCode, reply.value)
            is SubsysRadioReply.NotSent -> RilResult.NotSent(reply.reason)
            is SubsysRadioReply.Failed -> RilResult.Uncertain("the call failed after the send: ${reply.detail}")
        }
    }

    companion object {
        /** The default longest wait for the hook's answer. */
        val DEFAULT_TIMEOUT: Duration = 10.seconds

        /** The transaction of a read. A read changes nothing, so no journal transaction belongs to it. */
        val READ_TXN: TxnId = TxnId(-1L)

        /** The largest scene mode that `sendSceneMode` takes (near-field station exit). */
        const val MAX_SCENE_MODE: Int = 3

        /** The largest LTE physical cell id. */
        const val MAX_LTE_PCI: Int = 503

        /** The largest NR physical cell id. */
        const val MAX_NR_PCI: Int = 1007

        /** The largest EARFCN (3GPP TS 36.101). */
        const val MAX_EARFCN: Int = 262_143

        /** The largest NR-ARFCN (3GPP TS 38.104). */
        const val MAX_NR_ARFCN: Int = 3_279_165

        private const val NET_TYPE_NOT_SUPPORTED = "net_type_not_supported"

        /** The reason that [args] are out of range, or null when they are valid. */
        fun invalidReason(args: SubsysRadioArgs): String? = when (args) {
            is SubsysRadioArgs.BarCell -> cellReason(args.netCode, args.pci, args.arfcn)
            is SubsysRadioArgs.ResetBarCell -> cellReason(args.netCode, args.pci, args.arfcn)
            is SubsysRadioArgs.LockCell -> cellReason(args.netCode, args.pci, args.arfcn) ?: when {
                args.scs < 0 -> "scs_negative"
                args.band < 0 -> "band_negative"
                args.lockMode < 0 -> "lock_mode_negative"
                args.enableGsm1900 !in 0..1 -> "gsm1900_flag_not_0_or_1"
                else -> null
            }
            is SubsysRadioArgs.UnlockCell -> netCodeReason(args.netCode)
            is SubsysRadioArgs.SceneMode -> when {
                args.sceneId <= 0 -> "scene_not_positive"
                args.mode !in 0..MAX_SCENE_MODE -> "scene_mode_out_of_range"
                else -> null
            }
            is SubsysRadioArgs.SceneState -> if (args.sceneId > 0) null else "scene_not_positive"
        }

        private fun netCodeReason(netCode: Int): String? =
            if (netCode == OplusNetCode.LTE || netCode == OplusNetCode.NR) null else "net_code_unknown"

        private fun cellReason(netCode: Int, pci: Int, arfcn: Int): String? {
            netCodeReason(netCode)?.let { return it }
            val maxPci = if (netCode == OplusNetCode.LTE) MAX_LTE_PCI else MAX_NR_PCI
            val maxArfcn = if (netCode == OplusNetCode.LTE) MAX_EARFCN else MAX_NR_ARFCN
            return when {
                pci !in 0..maxPci -> "pci_out_of_range"
                arfcn !in 0..maxArfcn -> "arfcn_out_of_range"
                else -> null
            }
        }
    }
}
