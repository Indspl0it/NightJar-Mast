package dev.nightjar.mast.oem.oplus.ril

import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The arguments of one `ISubsysRadio` method. Each type belongs to exactly one method. Codes are
 * the vendor values that `com.oplus.subsys` passes on: [netCode] is the OPLUS cell type code (see
 * [OplusNetCode]).
 */
sealed interface SubsysRadioArgs {
    /** The method that takes these arguments. */
    val method: SubsysRadioMethod

    /** True when these arguments undo an earlier change: a revert method, or a scene exit. */
    val isRevert: Boolean get() = method.isRevert

    /**
     * Arguments of `setBarCellOpt(netCode, pci, arfcn)`. The call carries no duration: the radio HAL
     * keeps its own bar time. The codec fills the bar time slot of the proxy method (see
     * [SubsysRadioCodec.PROXY_BAR_TIME_SLOT_MS]).
     */
    data class BarCell(val netCode: Int, val pci: Int, val arfcn: Int) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.SET_BAR_CELL_OPT
    }

    /** Arguments of `resetBarCell(netCode, arfcn, pci)`: the cell of the bar to remove. */
    data class ResetBarCell(val netCode: Int, val arfcn: Int, val pci: Int) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.RESET_BAR_CELL
    }

    /** Arguments of `lockCellAndBand(LockCellInfo)`, field by field. */
    data class LockCell(
        val netCode: Int,
        val arfcn: Int,
        val pci: Int,
        val scs: Int,
        val band: Int,
        val enableGsm1900: Int,
        val lockMode: Int,
        val enforce: Boolean,
    ) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.LOCK_CELL_AND_BAND
    }

    /** Arguments of `unlockCellAndBand(netCode)`. */
    data class UnlockCell(val netCode: Int) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.UNLOCK_CELL_AND_BAND
    }

    /** Arguments of `sendSceneMode(sceneId, mode)`. Mode [OplusScenes.EXIT] is the revert. */
    data class SceneMode(val sceneId: Int, val mode: Int) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.SEND_SCENE_MODE
        override val isRevert: Boolean get() = mode == OplusScenes.EXIT
    }

    /** Arguments of `getSceneMode(int[] sceneIds)` for one scene. */
    data class SceneState(val sceneId: Int) : SubsysRadioArgs {
        override val method: SubsysRadioMethod get() = SubsysRadioMethod.GET_SCENE_MODE
    }
}

/**
 * One privileged call into `com.oplus.subsys`.
 *
 * @property methodName The `ISubsysRadio` method name from the allow-list. Never a transaction code.
 * @property service The service instance: `slot1` for SIM slot 0, `slot2` for SIM slot 1.
 * @property args The arguments of the method.
 * @property txn The journal transaction of the change, never 0.
 */
data class SubsysRadioRequest(
    val methodName: String,
    val service: String,
    val args: SubsysRadioArgs,
    val txn: TxnId,
) {
    init {
        require(methodName == args.method.methodName) { "The arguments do not belong to $methodName" }
        require(service in SERVICES) { "Not an ISubsysRadio service: $service" }
        require(txn.value != 0L) { "A privileged call needs a journal transaction" }
    }

    companion object {
        /** The service instances of the reference phone, by SIM slot index. */
        val SERVICES: List<String> = listOf("slot1", "slot2")
    }
}

/** The answer of the hook to one [SubsysRadioRequest]. */
sealed interface SubsysRadioReply {
    /**
     * The service ran the method and answered with [resultCode]. 0 is success. A read method also
     * gives [value] (the scene state for `getSceneMode`), or null when the answer held none.
     */
    data class Answered(val resultCode: Int, val value: Int? = null) : SubsysRadioReply

    /**
     * The hook did not send the call: no hook, no service, a hook refusal or a busy queue.
     * Nothing reached the modem.
     */
    data class NotSent(val reason: String) : SubsysRadioReply

    /** The hook sent the call and it failed without a result code, for example a binder error. */
    data class Failed(val detail: String) : SubsysRadioReply
}

/**
 * The privileged call of the LSPosed hook into `com.oplus.subsys`. The app binds it to the hook
 * command channel. Tests use a fake.
 */
fun interface SubsysRadioChannel {
    /** Sends [request] and returns the answer. It may suspend until the hook answers. */
    suspend fun call(request: SubsysRadioRequest): SubsysRadioReply
}
