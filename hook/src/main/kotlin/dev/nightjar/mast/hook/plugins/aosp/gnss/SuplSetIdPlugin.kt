package dev.nightjar.mast.hook.plugins.aosp.gnss

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.PolicySnapshot

/**
 * Withholds the SIM identity from SUPL in the system server.
 *
 * When the GNSS HAL starts a SUPL session, it asks the framework for the SET ID:
 * `GnssLocationProvider.onRequestSetID(flags)`. Flag bit 0 asks for the IMSI, bit 1 for the phone
 * number; the framework answers the HAL with `setAgpsSetId(type, id)`. With the hold on, the
 * plug-in changes the flags to 0 before the original method runs, so the stock code answers type 0
 * (no SET ID) with an empty ID. That is a refusal: the plug-in never sends an invented identity.
 *
 * - The hold is on only when the app's policy snapshot has `set_id=withhold` in the entry of
 *   [ID] ([SetIdPolicy]).
 */
@NjHook
class SuplSetIdPlugin internal constructor(
    private val targetClass: String,
    private val attach: (String) -> Unit,
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit,
) : HookPlugin {

    constructor() : this(
        targetClass = TARGET_CLASS,
        attach = { id -> HookChannels.attach(id) },
        registerPolicy = { applier -> PolicySnapshots.register(applier) },
    )

    override val id: String = ID

    override val scope: HookScope = HookScope.SYSTEM

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = apiLevel >= MIN_API

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val method = sink.findMethod(targetClass, TARGET_METHOD, Integer.TYPE) ?: return
        registerPolicy(SetIdPolicy::apply)
        if (sink.safeHook(method, SetIdCallback())) attach(sink.hookId)
    }

    private class SetIdCallback : HookCallback {
        override fun before(call: HookCall) {
            if (!SetIdPolicy.withhold || call.argCount != 1) return
            val flags = call.arg(0) as? Int ?: return
            if (flags == NO_SET_ID) return
            call.replaceArg(0, NO_SET_ID)
        }
    }

    internal companion object {
        const val ID: String = "aosp_supl_set_id"
        const val MIN_API: Int = 34
        const val TARGET_CLASS: String = "com.android.server.location.gnss.GnssLocationProvider"
        const val TARGET_METHOD: String = "onRequestSetID"

        /** The flags that ask for no SET ID: the framework then answers type 0 with an empty ID. */
        const val NO_SET_ID: Int = 0
    }
}

/** The SET ID hold that the app's policy snapshot asks for. */
object SetIdPolicy {
    /** The parameter of the hold in the entry of [SuplSetIdPlugin.ID]. */
    const val PARAM: String = "set_id"

    /** The parameter value that turns the hold on. Any other value, or none, turns it off. */
    const val WITHHOLD: String = "withhold"

    /** True while the hold is on. */
    @Volatile
    var withhold: Boolean = false
        private set

    /** True when [snapshot] turns the hold on. */
    fun withholdOf(snapshot: PolicySnapshot): Boolean {
        val entry = snapshot.hooks.firstOrNull { it.hook_id == SuplSetIdPlugin.ID } ?: return false
        return entry.params.firstOrNull { it.key == PARAM }?.value_ == WITHHOLD
    }

    /** Sets [withhold] from [snapshot]. */
    fun apply(snapshot: PolicySnapshot) {
        withhold = withholdOf(snapshot)
    }
}
