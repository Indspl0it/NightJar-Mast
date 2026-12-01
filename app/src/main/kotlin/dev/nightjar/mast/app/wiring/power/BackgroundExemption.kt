package dev.nightjar.mast.app.wiring.power

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/**
 * One OEM part of the background exemption: a fixed root script and the key of its result line.
 * An OEM module contributes it into a set, so the shared code never names an OEM.
 */
interface BackgroundExemptionStep {
    /** A short name for the log, for example `oplus_freezer`. */
    val name: String

    /**
     * The root script for [packageName], or null when this phone needs nothing from this step
     * (another OEM, or the device profile has no data for it). It must touch only [packageName],
     * read before it writes, and print its result as `key=value` lines. It can block (it may read
     * the device profile), so call it off the main thread.
     */
    fun script(packageName: String): String?

    /**
     * The value that this step replaced, found in the result lines of its script, or null when it
     * replaced nothing. The app tells the bridge, so an uninstall can put the value back.
     */
    fun replacedValue(packageName: String, results: Map<String, String>): ReplacedValue? = null
}

/**
 * A value that an OEM step replaced.
 *
 * @property kind The kind of the setting, for example `oplus_freezer`. It names the bridge target.
 * @property value The value text from before the change.
 */
data class ReplacedValue(val kind: String, val value: String)

/**
 * Keeps Android and OEM battery management from stopping or freezing NightJar in the background,
 * through the root shell, with no prompt to the user.
 *
 * The Android part, for every phone ([aospScript]):
 * - the battery optimization allow-list (`deviceidle whitelist`), so Doze and App Standby do not
 *   defer the app,
 * - the background run app operations (`RUN_ANY_IN_BACKGROUND`, `RUN_IN_BACKGROUND`), when they
 *   are restricted,
 * - the standby bucket "active", when the app is in a lower bucket.
 *
 * Then each OEM step ([BackgroundExemptionStep]) adds its own part. An OEM freezer can ignore the
 * Android allow-list: on the reference phone an app on that list was still frozen.
 *
 * Every command reads the current state first and changes only what differs, so the run is
 * idempotent and safe at each app start. Every command names only the app's own package. All parts
 * run in one root shell call.
 *
 * @param packageName The package of the app. It must be a valid package name.
 * @param steps The OEM steps.
 * @param shell The root shell.
 */
class BackgroundExemption(
    private val packageName: String,
    private val steps: List<BackgroundExemptionStep>,
    private val shell: BridgeLauncher.RootShell,
) {
    init {
        require(PACKAGE_NAME.matches(packageName)) { "Not a valid package name" }
    }

    /**
     * Runs the script. Returns the `key=value` result lines, plus `root=no` when the shell did not
     * run as root. Never throws: a step or shell error gives a result without its lines. Blocks for
     * the shell, at most [TIMEOUT_MS].
     */
    fun apply(): Map<String, String> {
        val oem = steps.mapNotNull { step ->
            try {
                step.script(packageName)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                null
            }
        }
        val output = try {
            shell.run(script(oem), TIMEOUT_MS)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
        val asRoot = output != null && output.exitCode >= 0 &&
            output.stdout.lineSequence().firstOrNull()?.trim() == ROOT_UID
        if (output == null || !asRoot) return mapOf(ROOT_KEY to "no")
        return resultsOf(output.stdout)
    }

    /** The whole root script: the root check, the Android part, then each OEM part. */
    internal fun script(oemScripts: List<String>): String = buildString {
        append("id -u\n")
        append(aospScript(packageName))
        for (part in oemScripts) {
            append(part)
            if (!part.endsWith('\n')) append('\n')
        }
        append("exit 0\n")
    }

    companion object {
        /** The longest wait for the root shell. The first call can wait for the root prompt. */
        const val TIMEOUT_MS: Long = 30_000L

        private const val ROOT_UID = "0"
        private const val ROOT_KEY = "root"
        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        private val RESULT_LINE = Regex("([a-z][a-z0-9_]{0,63})=([a-z0-9_]{1,32})")

        /**
         * The Android part for [packageName]. It prints `aosp_idle`, `aosp_appops` and
         * `aosp_bucket`, each `kept`, `set` or `failed`. Standby bucket 5 (exempted) and 10
         * (active) are kept as they are.
         */
        internal fun aospScript(packageName: String): String {
            require(PACKAGE_NAME.matches(packageName)) { "Not a valid package name" }
            val p = packageName
            val listed = "dumpsys deviceidle whitelist 2>/dev/null | grep -qF \",$p,\""
            return buildString {
                append("if $listed; then echo aosp_idle=kept; else cmd deviceidle whitelist +$p >/dev/null 2>&1; ")
                append("if $listed; then echo aosp_idle=set; else echo aosp_idle=failed; fi; fi\n")
                append("ops=kept\n")
                for (op in listOf("RUN_ANY_IN_BACKGROUND", "RUN_IN_BACKGROUND")) {
                    append("case \"\$(cmd appops get $p $op 2>/dev/null)\" in *ignore*|*deny*|*errored*) ")
                    append("cmd appops set $p $op allow >/dev/null 2>&1; ops=set ;; esac\n")
                }
                append("echo aosp_appops=\$ops\n")
                append("case \"\$(am get-standby-bucket $p 2>/dev/null | tr -d ' \\r')\" in ")
                append("5|10) echo aosp_bucket=kept ;; ")
                append("*) am set-standby-bucket $p active >/dev/null 2>&1; echo aosp_bucket=set ;; esac\n")
            }
        }

        /** The `key=value` result lines of [output]. Other lines are ignored. */
        internal fun resultsOf(output: String): Map<String, String> = output.lineSequence()
            .mapNotNull { RESULT_LINE.matchEntire(it.trim()) }
            .associate { it.groupValues[1] to it.groupValues[2] }
    }
}
