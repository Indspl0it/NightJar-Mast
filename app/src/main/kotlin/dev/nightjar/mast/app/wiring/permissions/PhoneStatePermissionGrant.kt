package dev.nightjar.mast.app.wiring.permissions

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/** What happened to one permission that the app grants to itself through the root shell. */
enum class PermissionGrantOutcome {
    /** The app had the permission already. Nothing ran. */
    ALREADY_GRANTED,

    /** The root shell granted the permission. */
    GRANTED,

    /** The root shell ran, but the permission is still not granted. */
    NOT_GRANTED,

    /** The root shell did not start or did not finish. The permission is still not granted. */
    NO_ROOT,
}

/**
 * Grants the runtime permission of the call state source to the app itself, through the root
 * shell.
 *
 * The call state of each SIM needs a runtime permission ([PERMISSIONS]). Without it the call
 * source cannot register, so NightJar cannot tell when a call is active. NightJar is a root app,
 * so it grants the permission to itself instead of asking the user. The app asks for no SMS
 * permission and no outgoing call permission.
 *
 * The command touches only this app's own package. The exit status of `pm` is not trusted. The
 * result of each permission comes from [isGranted] after the script.
 *
 * @param packageName The package of the app. It must be a valid package name.
 * @param isGranted Reads the current grant state of one permission for the app.
 * @param shell The root shell.
 */
class PhoneStatePermissionGrant(
    private val packageName: String,
    private val isGranted: (String) -> Boolean,
    private val shell: BridgeLauncher.RootShell,
) {
    init {
        require(PACKAGE_NAME.matches(packageName)) { "Not a valid package name" }
    }

    /**
     * Grants each permission in [PERMISSIONS] that the app does not have yet. Runs the root shell
     * at most once, and not at all when the app has every permission. Never throws: a read or
     * shell error gives [PermissionGrantOutcome.NO_ROOT] or [PermissionGrantOutcome.NOT_GRANTED].
     * Blocks for the shell, at most [TIMEOUT_MS]. Call it off the main thread.
     */
    fun grantMissing(): Map<String, PermissionGrantOutcome> {
        val before = PERMISSIONS.associateWith { safeIsGranted(it) }
        val missing = PERMISSIONS.filter { before[it] != true }
        if (missing.isEmpty()) return PERMISSIONS.associateWith { PermissionGrantOutcome.ALREADY_GRANTED }

        // The script prints the user id first. Only "0" proves that the commands ran as root.
        val ran = try {
            val result = shell.run(script(missing), TIMEOUT_MS)
            result.exitCode >= 0 && result.stdout.lineSequence().firstOrNull()?.trim() == ROOT_UID
        } catch (e: Exception) {
            false
        }
        return PERMISSIONS.associateWith { permission ->
            when {
                before[permission] == true -> PermissionGrantOutcome.ALREADY_GRANTED
                safeIsGranted(permission) -> PermissionGrantOutcome.GRANTED
                ran -> PermissionGrantOutcome.NOT_GRANTED
                else -> PermissionGrantOutcome.NO_ROOT
            }
        }
    }

    /** The root script for [missing]. Each command is independent: one failure does not stop the next. */
    internal fun script(missing: List<String>): String = buildString {
        append("id -u\n")
        for (permission in missing) {
            append("pm grant ").append(packageName).append(' ').append(permission).append(QUIET).append('\n')
        }
        append("exit 0\n")
    }

    // A read that fails counts as not granted, so the shell runs and the result stays honest.
    private fun safeIsGranted(permission: String): Boolean = try {
        isGranted(permission)
    } catch (e: Exception) {
        false
    }

    companion object {
        /** The phone state permission: the call state of each SIM. */
        const val READ_PHONE_STATE: String = "android.permission.READ_PHONE_STATE"

        /** Every permission of the call state source, in grant order. */
        val PERMISSIONS: List<String> = listOf(READ_PHONE_STATE)

        /** The longest wait for the root shell. The first call can wait for the root prompt. */
        const val TIMEOUT_MS: Long = 20_000L

        private const val QUIET = " >/dev/null 2>&1"

        private const val ROOT_UID = "0"

        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    }
}
