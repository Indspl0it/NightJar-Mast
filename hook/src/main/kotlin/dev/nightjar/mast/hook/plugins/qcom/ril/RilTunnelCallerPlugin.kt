package dev.nightjar.mast.hook.plugins.qcom.ril

import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.plugins.aosp.ril.RilCallerPlugin

/**
 * Attributes vendor requests that apps send through the Qualcomm message tunnel service.
 *
 * It is the only plug-in of the message tunnel scope, so no other hook loads in that package or
 * in the `com.qti.phone` process. It uses the same audit as [RilCallerPlugin]: the binder caller is
 * the app, the tunnel's own process and the expected callers are never reported, and request
 * contents are never read.
 *
 * The class and method names of the tunnel binder entries are data, not code: the device profile
 * item `tunnel_entry` of this plug-in lists them as `Class#method` names, and the plug-in hooks
 * them when the names arrive in the policy entry. A name that is not in the process is reported as
 * unresolved in the manifest.
 *
 * Observation only.
 */
@NjHook
class RilTunnelCallerPlugin internal constructor(
    private val audit: RilCallerPlugin,
) : HookPlugin by audit {

    constructor() : this(
        RilCallerPlugin(
            targets = emptyList(),
            id = RilCallerPlugin.TUNNEL_ID,
            scope = HookScope.QCRIL_TUNNEL,
            dataItem = RilCallerPlugin.TUNNEL_ITEM,
        ),
    )
}
