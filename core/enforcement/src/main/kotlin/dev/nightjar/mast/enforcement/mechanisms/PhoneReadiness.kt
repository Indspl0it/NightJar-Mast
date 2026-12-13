package dev.nightjar.mast.enforcement.mechanisms

import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult

/**
 * The one mapping of "the phone is not ready" for every action that reads or writes through the
 * root helper or the hook of the phone process.
 *
 * The phone is not ready while its process restarts (the phone service is not registered or its
 * binder died) and while it has not loaded the SIM's saved settings (it gives a default value).
 * That state passes: a change then is refused before any journal entry, with [DETAIL], and the
 * event that says the phone is ready again lets the reconciler run the change. It is never a
 * failed change and never "missing on this phone".
 */
object PhoneReadiness {
    /** The reason of a read while the phone has not loaded the SIM's saved allowed network types. */
    const val NOT_LOADED: String = "allowed_types_not_loaded"

    /** The start of every refusal detail that means "the phone is not ready". */
    const val PREFIX: String = "phone_not_ready:"

    /** The refusal detail of a change while the phone is not ready. */
    const val DETAIL: String = "$PREFIX the phone service is not running or has not loaded the SIM settings"

    /**
     * True when a refusal with [reason] and [detail] says the phone is not ready. The runtime gives
     * it the cause "not ready", which the next reconcile pass (for example the phone-ready event)
     * tries again, never "capability missing".
     */
    fun isRefusal(reason: RefuseReason, detail: String): Boolean =
        reason == RefuseReason.NOT_AVAILABLE && detail.startsWith(PREFIX)

    /** True when [reason] of an unavailable read or call means "the phone is not ready". */
    fun isNotReady(reason: String): Boolean = reason == RootBinderReasons.SERVICE_NOT_READY || reason == NOT_LOADED

    fun isNotReady(reading: MaskReading?): Boolean = reading is MaskReading.Unavailable && isNotReady(reading.reason)

    fun isNotReady(result: RootBinderResult?): Boolean = result is RootBinderResult.Unavailable && isNotReady(result.reason)

    /** The preflight refusal while the phone is not ready. */
    fun refusal(): PreflightResult.Refused = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, DETAIL)

    /** The apply refusal when the phone stopped being ready after the preflight. Nothing was written. */
    fun applyRefusal(): ApplyResult.Refused = ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, DETAIL)

    /** The revert refusal while the phone is not ready. Nothing was written; the entry stays open. */
    fun revertRefusal(): RevertResult.Refused = RevertResult.Refused(RefuseReason.NOT_AVAILABLE, DETAIL)
}
