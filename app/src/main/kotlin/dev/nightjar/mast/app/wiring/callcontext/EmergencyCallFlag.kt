package dev.nightjar.mast.app.wiring.callcontext

import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult

/**
 * The answer to "is the phone in an emergency call now?". The call service of Android applies the
 * SIM, the network and the country emergency number lists, so NightJar keeps no number list and the
 * answer is right in every country. It is asked once for each call state event, never on a schedule.
 */
fun interface EmergencyCallFlag {
    /** True when an emergency call is in progress. False when the answer is not available. */
    suspend fun inEmergencyCall(): Boolean
}

/**
 * Asks the root helper, which runs with the shell identity and may read the emergency call state of
 * the telecom service. A normal app may not read it. When the helper cannot answer (no root, the
 * method is missing, a timeout), the call counts as a normal call: NightJar still makes no change
 * during the call, and only the detector rules that stay quiet during an emergency call lose that quiet.
 */
class RootBinderEmergencyCallFlag(private val invoker: RootBinderInvoker) : EmergencyCallFlag {
    override suspend fun inEmergencyCall(): Boolean =
        (invoker.call(RootBinderRequest.GetEmergencyCall) as? RootBinderResult.BoolValue)?.value ?: false
}
