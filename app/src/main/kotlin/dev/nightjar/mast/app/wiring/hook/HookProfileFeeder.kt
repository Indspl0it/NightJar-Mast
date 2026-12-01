package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.OemValue

/**
 * Turns the device profile into hook parameters, so a hook plug-in never builds in a phone model,
 * a firmware class name or a method name.
 *
 * The profile item group `oem.hooks` has one item for each hook plug-in, named by the plug-in id.
 * Each value is a list of `name=value` texts. The values of one name keep their order and travel as
 * one parameter `name`, joined with `|`. For example `oem.hooks.oplus_keylog = ["handler=A#m",
 * "handler=B#m"]` becomes the parameter `handler = "A#m|B#m"` of the policy entry `oplus_keylog`.
 * The plug-in reads it with its `HookTargetData`.
 *
 * The OPLUS plug-ins also take the item `loader_source=Class#member` for a phone that loads its
 * telephony classes in a class loader of its own. `member` is a static field that holds the loader,
 * the method that creates or returns it (a late hook), or `<init>` for a class of loaders. The
 * plug-in then looks its class names up in each loader that source gives, not in the loader of the
 * phone process (`OemLoaderSource` in the hook module).
 *
 * Two lists come from other profile data, so the profile does not repeat them: the app IDs of the
 * known modem clients (`transports.known_modem_clients`) become `known_app_ids` of the two
 * request audit hooks, unless the group `oem.hooks` sets that name itself.
 *
 * A hook whose policy entry also has a feature parameter (for example the SET ID hold of the SUPL hook)
 * must not be named in `oem.hooks`: the two writers would replace each other's parameters.
 */
object HookProfileParams {
    /** The group of the profile `oem` section that holds the hook parameters. */
    const val OEM_KEY: String = "hooks"

    /** The hooks that audit vendor radio requests, and the parameter that lists their known callers. */
    private val REQUEST_AUDIT_HOOKS: List<String> = listOf("aosp_ril_caller", "aosp_ril_tunnel_caller")
    private const val KNOWN_APP_IDS: String = "known_app_ids"
    private const val SEPARATOR: String = "|"

    /** UIDs of one Android user span this many values. */
    private const val PER_USER_RANGE: Long = 100_000L

    /** Most parameters and values that one hook takes. The hook side keeps the same bounds. */
    private const val MAX_PARAMS: Int = 32
    private const val MAX_VALUES: Int = 16
    private const val MAX_VALUE_CHARS: Int = 256

    /** The parameters of each hook in [profile]: hook id to parameter name to value. Empty for no profile. */
    fun of(profile: DeviceProfile?): Map<String, Map<String, String>> {
        profile ?: return emptyMap()
        return build(profile.oem[OEM_KEY].orEmpty(), profile.transports.knownModemClients.mapNotNull { it.uid })
    }

    /** The parameters from the `oem.hooks` [group] and the UIDs of the known modem clients. */
    internal fun build(group: Map<String, OemValue>, clientUids: List<Long>): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, MutableMap<String, String>>()
        for ((hookId, value) in group) {
            val texts = (value as? OemValue.Texts)?.texts ?: continue
            val byName = LinkedHashMap<String, MutableList<String>>()
            for (text in texts) {
                val at = text.indexOf('=')
                if (at <= 0) continue
                val name = text.substring(0, at).trim()
                val item = text.substring(at + 1).trim()
                if (name.isEmpty() || item.isEmpty() || item.length > MAX_VALUE_CHARS || SEPARATOR in item) continue
                val values = byName.getOrPut(name) { ArrayList() }
                if (values.size < MAX_VALUES) values += item
            }
            val params = byName.entries.take(MAX_PARAMS).associate { it.key to it.value.joinToString(SEPARATOR) }
            if (params.isNotEmpty()) out.getOrPut(hookId) { LinkedHashMap() }.putAll(params)
        }
        val appIds = clientUids
            .map { (it % PER_USER_RANGE).toString() }
            .distinct()
            .take(MAX_VALUES)
        if (appIds.isNotEmpty()) {
            for (hookId in REQUEST_AUDIT_HOOKS) {
                out.getOrPut(hookId) { LinkedHashMap() }.putIfAbsent(KNOWN_APP_IDS, appIds.joinToString(SEPARATOR))
            }
        }
        return out
    }
}

/**
 * Gives each hook the parameters that [HookProfileParams] builds from the device profile.
 *
 * It runs once at app start. A hook that already has the same parameters is left alone, so a
 * restart of the app pushes nothing. A hooked process that starts later gets the parameters in the
 * policy table that the hub keeps (the hub stores them with the table).
 *
 * @param params The parameters of each hook, normally [HookProfileParams.of] of the matched profile.
 * @param current The parameters that the hub holds for a hook, or null for none.
 * @param push Sets the parameters of a hook.
 */
class HookProfileFeeder(
    private val params: () -> Map<String, Map<String, String>>,
    private val current: (String) -> Map<String, String>?,
    private val push: suspend (String, Map<String, String>) -> ControlResult,
) {
    /** Pushes the parameters that differ. Returns the number of hooks that were pushed. */
    suspend fun step(): Int {
        var pushed = 0
        for ((hookId, params) in params()) {
            if (current(hookId) == params) continue
            when (val result = push(hookId, params)) {
                is ControlResult.Done, ControlResult.Unsupported -> pushed++
                else -> NjLog.w(TAG, "The profile parameters of a hook were not pushed: $result")
            }
        }
        return pushed
    }

    private companion object {
        const val TAG = "NjHookProfile"
    }
}
