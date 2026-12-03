package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.root_toggle.GuardOutcome
import dev.nightjar.mast.enforcement.actions.root_toggle.HeldSetting
import dev.nightjar.mast.enforcement.actions.root_toggle.SettingGuardPort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The setting guard of the phone-process hook on the hook policy channel of [HookHubLink]. The
 * holds are parameters of the entry of the hook [HOOK_ID]; the hook module reads the same names:
 * - `hold.<setting>.<slot>.<owner>` = `1` or `0` for each held setting.
 * - `writer_uids` = the uids whose phone-service calls are NightJar's own writes: the root helper
 *   (uid 0) and this app.
 *
 * Only the IMS settings that the hook guards are sent (Wi-Fi calling and VoLTE, per SIM); the
 * other settings of [held values][HeldSetting] are left out. Each owner changes only its own keys,
 * in the push worker of the link, so two owners never undo each other. A change that sends nothing
 * new does not push.
 *
 * @param appUid The uid of this app.
 */
class HubSettingGuardPort(private val link: HookHubLink, private val appUid: Int) : SettingGuardPort {

    override suspend fun hold(owner: String, values: Map<HeldSetting, Boolean>): GuardOutcome {
        if (!OWNER.matches(owner)) {
            NjLog.w(TAG, "Not a valid hold owner; nothing held.")
            return GuardOutcome.FAILED
        }
        val mine = paramsOf(owner, values)
        val changed = AtomicBoolean(false)
        val result = try {
            link.updateHookParams(HOOK_ID) { current ->
                merged(current, owner, mine, appUid).also { if (it != current?.takeIf { c -> c.isNotEmpty() }) changed.set(true) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "hold owner=$owner result=failed:${e.javaClass.simpleName}")
            return GuardOutcome.FAILED
        }
        val outcome = when (result) {
            is ControlResult.Done -> GuardOutcome.HELD
            ControlResult.Unsupported -> GuardOutcome.NO_HOOK
            is ControlResult.Failed, is ControlResult.Refused -> GuardOutcome.FAILED
        }
        // Only a change is logged: an observe that finds the same holds sends and logs nothing.
        if (changed.get() || outcome != GuardOutcome.HELD) {
            NjLog.i(TAG, "hold owner=$owner settings=${mine.keys.joinToString { it.removePrefix(HOLD_PREFIX).substringBeforeLast('.') + "=" + mine[it] }} result=${outcome.name.lowercase()}")
        }
        return outcome
    }

    companion object {
        private const val TAG = "NjSettingGuard"

        /** The hook ID of the IMS setting guard in the phone process. */
        const val HOOK_ID: String = "aosp_ims_setting_guard"

        /** The prefix of a hold parameter. */
        const val HOLD_PREFIX: String = "hold."

        /** The parameter with the writer uids. */
        const val WRITER_UIDS: String = "writer_uids"

        /** The uid of the root helper that makes NightJar's phone-service calls. */
        const val ROOT_UID: Int = 0

        /** An owner is one action target: letters, digits, `_` and `@`, never a dot. */
        private val OWNER = Regex("[A-Za-z0-9_@]{1,80}")

        /** The wire name of each setting that the hook guards. */
        private val WIRE: Map<RootToggle, String> = mapOf(
            RootToggle.IMS_WIFI_CALLING to "wfc",
            RootToggle.IMS_VOLTE to "volte",
        )

        /** The hold parameters of [owner] for [values]: guarded per-SIM settings only. */
        fun paramsOf(owner: String, values: Map<HeldSetting, Boolean>): Map<String, String> {
            val params = sortedMapOf<String, String>()
            for ((setting, value) in values) {
                val wire = WIRE[setting.toggle] ?: continue
                val slot = setting.slot ?: continue
                params["$HOLD_PREFIX$wire.$slot.$owner"] = if (value) "1" else "0"
            }
            return params
        }

        /**
         * [current] with the hold keys of [owner] replaced by [mine]. With no hold left the entry
         * goes away (null); otherwise it carries the writer uids.
         */
        fun merged(current: Map<String, String>?, owner: String, mine: Map<String, String>, appUid: Int): Map<String, String>? {
            val next = LinkedHashMap<String, String>()
            current.orEmpty().forEach { (key, value) ->
                if (key.startsWith(HOLD_PREFIX) && ownerOf(key) != owner) next[key] = value
            }
            next.putAll(mine)
            if (next.isEmpty()) return null
            next[WRITER_UIDS] = listOf(ROOT_UID, appUid).distinct().joinToString(",")
            return next
        }

        /** The owner part of a hold key `hold.<setting>.<slot>.<owner>`, or null. */
        private fun ownerOf(key: String): String? =
            key.removePrefix(HOLD_PREFIX).split('.', limit = 3).getOrNull(2)
    }
}
