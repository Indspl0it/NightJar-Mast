package dev.nightjar.mast.oem.oplus.scene

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.RilResult

/** Gives the modem scene number of the redirect skip from the device profile, or null when it names none. */
fun interface OplusSceneSource {
    fun sceneId(): Int?
}

/** The answer of [OplusScenePort.send]. */
enum class SceneSend {
    /** The service ran the call and answered success. */
    TAKEN,

    /** Nothing changed: the call was refused, not sent, or the service answered an error. */
    NOT_TAKEN,

    /** The call may have reached the modem, but no clear answer came back. */
    UNCERTAIN,
}

/** Reads and sets the redirect-skip scene of one SIM slot. Tests use a fake. */
interface OplusScenePort {
    /** The state of the scene on [slot] (0 exit, 1 enter), or null when it cannot be read. */
    suspend fun read(slot: Int): Int?

    /** Sends scene mode [mode] on [slot] with the journal transaction [txn]. */
    suspend fun send(slot: Int, mode: Int, txn: TxnId): SceneSend
}

/**
 * [OplusScenePort] on the OPLUS subsys calls of the hook ([OplusRilPrimitives]). The scene number
 * comes from [source]. Without a scene number nothing can be read or sent.
 */
class RilOplusScenePort(
    private val primitives: OplusRilPrimitives,
    private val source: OplusSceneSource,
) : OplusScenePort {
    override suspend fun read(slot: Int): Int? {
        val scene = source.sceneId() ?: return null
        val result = primitives.readSceneMode(SimSlot(slot), scene)
        return if (result is RilResult.Done && result.succeeded) result.value else null
    }

    override suspend fun send(slot: Int, mode: Int, txn: TxnId): SceneSend {
        val scene = source.sceneId() ?: return SceneSend.NOT_TAKEN
        return when (val result = primitives.sendSceneMode(SimSlot(slot), scene, mode, txn)) {
            is RilResult.Done -> if (result.succeeded) SceneSend.TAKEN else SceneSend.NOT_TAKEN
            is RilResult.Uncertain -> SceneSend.UNCERTAIN
            is RilResult.Refused, is RilResult.Invalid, is RilResult.NotSent -> SceneSend.NOT_TAKEN
        }
    }
}
