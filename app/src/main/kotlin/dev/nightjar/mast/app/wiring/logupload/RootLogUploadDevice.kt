package dev.nightjar.mast.app.wiring.logupload

import dev.nightjar.mast.app.wiring.bridge.BridgePackageEnable
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingNamespace
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.disable_log_upload.UploadSetting
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import nightjar.contract.v1.SystemCommand

/**
 * [LogUploadDevice] over the root shell: `pm` for the packages of user 0 and `settings` for the
 * settings. Each call is one fixed script. The only values in a script are a package name, a
 * setting key and a setting value, and each is checked first:
 * - a package name must be a valid Android package name;
 * - a setting key must match the key rule of [UploadSetting];
 * - a setting value goes in single quotes, so it must have no single quote and no control
 *   character, and at most [UploadSetting.MAX_VALUE_LENGTH] characters.
 * A value that fails a check is never sent: the call returns null, false or unknown. A shell that
 * does not start, times out or ends with an error gives the same.
 *
 * @param shell the root shell of the bridge launcher.
 * @param io runs the blocking shell calls.
 * @param packageEnable the bridge channel for package changes. When it is set, an enable or a disable
 *   goes to the bridge, which never disables the SMS role holder, and the shell does not change a
 *   package. A disable carries the SMS role holder and the check flag. Without it, `pm` in the shell
 *   makes the change (used by tests and by a build without the bridge channel).
 */
class RootLogUploadDevice(
    private val shell: BridgeLauncher.RootShell,
    private val io: CoroutineDispatcher,
    private val packageEnable: BridgePackageEnable? = null,
) : LogUploadDevice {

    override suspend fun packageState(pkg: String): PackageState? {
        if (!PACKAGE.matches(pkg)) return null
        val out = run(packageStateScript(pkg)) ?: return null
        return out.lines().map { it.trim() }.firstOrNull { it.startsWith(STATE_MARK) }
            ?.removePrefix(STATE_MARK)?.let { PackageState.of(it) }
    }

    override suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange {
        if (!PACKAGE.matches(pkg)) return PackageChange.FAILED
        packageEnable?.let { bridge ->
            return bridge.setEnabled(pkg, enabled, SystemCommand.PackageEnable.Action.ACTION_DISABLE_LOG_UPLOADER)
        }
        val command = if (enabled) "pm enable --user 0 $pkg" else "pm disable-user --user 0 $pkg"
        val result = runResult("$command 2>&1\n") ?: return PackageChange.FAILED
        // pm prints "Package <name> new state: <state>" on success.
        return if (result.exitCode == 0 && result.stdout.contains(NEW_STATE)) PackageChange.DONE else PackageChange.FAILED
    }

    override suspend fun readSetting(namespace: SettingNamespace, key: String): SettingRead {
        if (!KEY.matches(key)) return SettingRead.Unknown
        val out = run("v=\$(settings get ${namespace.key} $key) || exit 3\necho \"$VALUE_MARK\$v\"\n")
            ?: return SettingRead.Unknown
        val line = out.lineSequence().firstOrNull { it.startsWith(VALUE_MARK) } ?: return SettingRead.Unknown
        val value = line.removePrefix(VALUE_MARK).trimEnd('\r')
        if (value.length > UploadSetting.MAX_VALUE_LENGTH) return SettingRead.Unknown
        // The settings tool prints "null" for a setting that does not exist.
        return SettingRead.Value(value.takeUnless { it == MISSING })
    }

    override suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean {
        if (!KEY.matches(key)) return false
        val script = if (value == null) {
            "settings delete ${namespace.key} $key\n"
        } else {
            val quoted = quote(value) ?: return false
            "settings put ${namespace.key} $key $quoted\n"
        }
        return runResult(script)?.exitCode == 0
    }

    /** The output of [script] when it ended with exit code 0, else null. */
    private suspend fun run(script: String): String? = runResult(script)?.takeIf { it.exitCode == 0 }?.stdout

    private suspend fun runResult(script: String): BridgeLauncher.ShellResult? = withContext(io) {
        try {
            shell.run(script, TIMEOUT_MS).takeIf { it.exitCode != SHELL_NOT_STARTED }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
    }

    companion object {
        /** The time limit of one script. `pm` can take some seconds on a busy phone. */
        const val TIMEOUT_MS: Long = 15_000L

        private const val SHELL_NOT_STARTED: Int = -1
        private const val STATE_MARK: String = "NJ_STATE="
        private const val VALUE_MARK: String = "NJ_VALUE="
        private const val NEW_STATE: String = "new state:"
        private const val MISSING: String = "null"

        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val KEY = Regex("^[A-Za-z0-9_.:]{1,96}$")

        /**
         * The state script of [pkg]: not installed for user 0, disabled (any disabled state), or
         * enabled. The caller checked the name.
         */
        internal fun packageStateScript(pkg: String): String = buildString {
            append("if ! pm path --user 0 $pkg >/dev/null 2>&1; then echo ${STATE_MARK}${PackageState.NOT_INSTALLED.key}; exit 0; fi\n")
            append("l=\$(pm list packages -d --user 0 $pkg) || exit 3\n")
            append("if printf '%s\\n' \"\$l\" | grep -qxF 'package:$pkg'; then ")
            append("echo ${STATE_MARK}${PackageState.DISABLED.key}; else echo ${STATE_MARK}${PackageState.ENABLED.key}; fi\n")
        }

        /** [value] in single quotes, or null when it cannot be quoted safely. */
        internal fun quote(value: String): String? {
            if (value.length > UploadSetting.MAX_VALUE_LENGTH) return null
            if (value.any { it == '\'' || it < ' ' || it == '\u007f' }) return null
            return "'$value'"
        }
    }
}
