package dev.nightjar.mast.app.wiring.uninstall

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.JournalMirror
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/**
 * The bridge did not keep a revert entry: it refused the sync, or it skipped the entry. [code] is a
 * fixed short text (for example `target_invalid`), never an identifier. A [ShellRevertMirror.Sink]
 * throws it so that the mirror logs the target and the code.
 */
class RevertNotKeptException(val code: String) : Exception(code)

/**
 * Tells the bridge about each change that the app makes through its root shell, so that the
 * bridge can put it back after the app is uninstalled (the bridge keeps these entries next to the
 * root binder reverts and runs them in its uninstall clean-up).
 *
 * - A package that the app disables: target `package:<package>`. When the app enables it again,
 *   the entry is removed.
 * - A setting that the app changes: target `setting:<namespace>:<key>` with the value from before
 *   the change, or "absent" when the setting did not exist. The bridge keeps the first value it
 *   gets for a setting, which is the stock value. When the app writes the stock value back, the
 *   entry is removed.
 *
 * A failed send is logged and never stops the change: the feature works without the bridge, and
 * the bridge then cannot put that change back. A change whose old value cannot be read is made
 * too, and [oldValueNotSaved] reports it.
 *
 * @param sink sends one journal mirror entry to the bridge. It may throw.
 */
class ShellRevertMirror(private val sink: Sink) {

    /** Sends one entry to the bridge. */
    fun interface Sink {
        /** Sends [entry]. It may throw when the bridge did not keep it. */
        suspend fun send(entry: JournalMirror.Entry)
    }

    private val mutex = Mutex()

    // The first value seen for each setting in this process, which is the stock value.
    private val stock = HashMap<String, String?>()

    /** Call before the app disables [pkg], only when [pkg] is enabled now. */
    suspend fun packageDisabling(pkg: String) {
        send(applied(packageTarget(pkg), ByteString.EMPTY, prevAbsent = false))
    }

    /** Call after the app enabled [pkg] again. */
    suspend fun packageEnabled(pkg: String) {
        send(reverted(packageTarget(pkg)))
    }

    /**
     * Call before the app changes the setting [key] of [namespace] (`global`, `secure` or
     * `system`) from [previous] (null: the setting does not exist) to [next] (null: delete).
     */
    suspend fun settingChanging(namespace: String, key: String, previous: String?, next: String?) {
        val target = settingTarget(namespace, key)
        val entry = mutex.withLock {
            if (!stock.containsKey(target)) stock[target] = previous
            val first = stock[target]
            if (next == first) {
                stock.remove(target)
                reverted(target)
            } else {
                applied(target, previous?.encodeUtf8() ?: ByteString.EMPTY, prevAbsent = previous == null)
            }
        }
        send(entry)
    }

    /**
     * Call when the app changed a setting that a script wrote with a first-seen stock value, for
     * example the OEM freezer exemption. [target] names the setting (see [oemTarget]) and
     * [previous] is the value text from before the change. Only the first value of a target in this
     * process is sent: it is the stock value. The bridge puts it back after an uninstall.
     */
    suspend fun oemSettingChanging(target: String, previous: String) {
        val entry = mutex.withLock {
            if (stock.containsKey(target)) return@withLock null
            stock[target] = previous
            applied(target, previous.encodeUtf8(), prevAbsent = false)
        } ?: return
        send(entry)
    }

    /**
     * Call when the app changes [what] and the old value cannot be read. The change goes on. The
     * log says that the old value was not saved, so an uninstall cannot put it back.
     */
    fun oldValueNotSaved(what: String) {
        NjLog.w(TAG, "The old value of $what could not be read. The change was made, and the old value was not saved.")
    }

    private suspend fun send(entry: JournalMirror.Entry) {
        try {
            sink.send(entry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RevertNotKeptException) {
            NjLog.w(TAG, "The bridge did not keep the uninstall revert of ${entry.target} (${e.code}). An uninstall cannot put it back.")
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The bridge did not keep the uninstall revert of ${entry.target} (${e::class.java.simpleName}).")
        }
    }

    private fun applied(target: String, prev: ByteString, prevAbsent: Boolean) = JournalMirror.Entry(
        action_id = ACTION_ID,
        target = target,
        prev_bytes = prev,
        prev_absent = prevAbsent,
        state = EnforcementEvent.Phase.PHASE_APPLIED,
    )

    private fun reverted(target: String) = JournalMirror.Entry(
        action_id = ACTION_ID,
        target = target,
        state = EnforcementEvent.Phase.PHASE_REVERTED,
    )

    companion object {
        private const val TAG = "NjShellRevert"

        /** The action name of these entries in the bridge journal mirror. */
        const val ACTION_ID: String = "root_shell_change"

        /**
         * The bridge target of a provider row that a root script changed. [kind] is the recipe id of
         * the device profile (`row_revert_<kind>` in its OEM data), for example `oplus_freezer`. The
         * bridge puts the row back with that recipe.
         */
        fun oemTarget(kind: String, pkg: String): String = "oem:$kind:$pkg"

        /** The bridge target of a package that the app disabled. */
        fun packageTarget(pkg: String): String = "package:$pkg"

        /** The bridge target of a setting that the app changed. */
        fun settingTarget(namespace: String, key: String): String = "setting:$namespace:$key"
    }
}
