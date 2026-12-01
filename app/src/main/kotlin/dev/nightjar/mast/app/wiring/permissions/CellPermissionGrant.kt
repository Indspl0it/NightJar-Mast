package dev.nightjar.mast.app.wiring.permissions

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/**
 * Grants the location permissions that the framework cell sources need to the app itself, through
 * the root shell.
 *
 * The framework gives the serving and neighbour cells only to an app with fine location access.
 * NightJar watches the radio from a background service, and from the background the framework
 * also needs background location access: without it the cell reads give an empty list and a cell
 * listener that registers from the background is dropped without an error. The Status checks and
 * the Map then have no cell. NightJar is a root app, so it grants these permissions to itself
 * instead of asking the user for each one.
 *
 * Background location is a restricted permission: when the installer did not exempt it, a plain
 * grant can do nothing. For each restricted permission the script first sets the installer
 * exemption flag on the app's own package, then grants. Every command touches only this app's own
 * package. The permissions are granted in [PERMISSIONS] order, because the platform grants
 * background location only after fine location.
 *
 * The exit status of `pm` is not trusted, because a refused grant of a restricted permission ends
 * with status 0. The result of each permission comes from [isGranted] after the script.
 *
 * @param packageName The package of the app. It must be a valid package name.
 * @param isGranted Reads the current grant state of one permission for the app.
 * @param shell The root shell.
 */
class CellPermissionGrant(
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
            if (permission in RESTRICTED) {
                append("pm set-permission-flags ").append(packageName).append(' ').append(permission)
                    .append(' ').append(INSTALLER_EXEMPT_FLAG).append(QUIET).append('\n')
            }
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
        /** Fine location: the identity of each cell. */
        const val ACCESS_FINE_LOCATION: String = "android.permission.ACCESS_FINE_LOCATION"

        /** Coarse location: the platform grants fine location only together with it. */
        const val ACCESS_COARSE_LOCATION: String = "android.permission.ACCESS_COARSE_LOCATION"

        /** Background location: the cells also while no NightJar screen is open. */
        const val ACCESS_BACKGROUND_LOCATION: String = "android.permission.ACCESS_BACKGROUND_LOCATION"

        /** Every permission of the framework cell sources, in grant order. */
        val PERMISSIONS: List<String> = listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION, ACCESS_BACKGROUND_LOCATION)

        /** The permissions that the platform grants only with an exemption flag. */
        val RESTRICTED: Set<String> = setOf(ACCESS_BACKGROUND_LOCATION)

        /** The `pm set-permission-flags` flag that exempts a restricted permission. */
        const val INSTALLER_EXEMPT_FLAG: String = "restriction-installer-exempt"

        /** The longest wait for the root shell. The first call can wait for the root prompt. */
        const val TIMEOUT_MS: Long = 20_000L

        private const val QUIET = " >/dev/null 2>&1"

        private const val ROOT_UID = "0"

        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    }
}
