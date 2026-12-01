package dev.nightjar.mast.research.celllock

import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal val LOCK_TXN = TxnId(77L)

/** One call that the fake port got. */
internal sealed interface PortCall {
    data class Lock(val request: CellLockRequest) : PortCall

    data class Unlock(val sim: Int, val netType: LockNetType) : PortCall
}

/** Answers every call with [answer] and keeps the calls. [lockAvailable] can change during a test. */
internal class ScriptedLockPort(
    available: Boolean = true,
    var answer: suspend (PortCall) -> ResearchWriteOutcome = { ResearchWriteOutcome.Applied(LOCK_TXN, readBack = null) },
) : CellBandLockPort {
    val availability = MutableStateFlow(available)
    val calls = mutableListOf<PortCall>()

    override val lockAvailable: Flow<Boolean> = availability

    override suspend fun lock(request: CellLockRequest): ResearchWriteOutcome {
        val call = PortCall.Lock(request)
        calls += call
        return answer(call)
    }

    override suspend fun unlock(sim: Int, netType: LockNetType): ResearchWriteOutcome {
        val call = PortCall.Unlock(sim, netType)
        calls += call
        return answer(call)
    }
}

/** A valid lock request for a test. */
internal fun lockRequest(sim: Int = 0): CellLockRequest =
    CellLockRequest(sim = sim, netType = LockNetType.LTE, arfcn = 1300, pci = 123, band = 3)
