package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/**
 * [ModuleBridge] through the root shell, for builds where the bridge has no module request yet.
 *
 * The module's own files are never deleted here: a `remove` flag lets the root manager do it at boot.
 *
 * Install checks the staged zip against the expected sha256 again as root, then runs the install
 * command of the root manager that is present: `magisk --install-module`, `ksud module install`
 * or `apd module install`. Remove marks only the NightJar module for removal: the module's
 * `remove` file for Magisk (what the Magisk app does), `ksud module uninstall` or
 * `apd module uninstall`. It never runs `magisk --remove-modules`, because that removes every
 * module of the user.
 *
 * Every script is fixed text. The only values in it are the staged path and the module id (both
 * constants) and a sha256 that matches `[0-9a-f]{64}`. No caller text reaches the shell. The
 * change takes effect after a restart; the caller offers it.
 */
public class ShellModuleBridge(private val shell: BridgeLauncher.RootShell) : ModuleBridge {

    override fun install(sha256: String): BridgeModuleResult {
        if (!SHA256.matches(sha256)) return BridgeModuleResult.Refused(CODE_BAD_SHA)
        return answer(shell.run(installScript(sha256), INSTALL_TIMEOUT_MS))
    }

    override fun remove(): BridgeModuleResult = answer(shell.run(SCRIPT_REMOVE, REMOVE_TIMEOUT_MS))

    private fun answer(result: BridgeLauncher.ShellResult): BridgeModuleResult = when (result.exitCode) {
        0 -> BridgeModuleResult.Done
        -1 -> BridgeModuleResult.Unavailable
        EXIT_NO_STAGED_ZIP -> BridgeModuleResult.Refused(CODE_NO_STAGED_ZIP)
        EXIT_HASH_MISMATCH -> BridgeModuleResult.Refused(CODE_HASH_MISMATCH)
        EXIT_NO_MANAGER -> BridgeModuleResult.Refused(CODE_NO_MANAGER)
        EXIT_NOT_INSTALLED -> BridgeModuleResult.Refused(CODE_NOT_INSTALLED)
        else -> BridgeModuleResult.Failed(bounded(result.stdout.ifBlank { "exit ${result.exitCode}" }))
    }

    public companion object {
        /** Fixed refusal codes. */
        public const val CODE_BAD_SHA: String = "bad_sha256"
        public const val CODE_NO_STAGED_ZIP: String = "no_staged_zip"
        public const val CODE_HASH_MISMATCH: String = "staged_hash_mismatch"
        public const val CODE_NO_MANAGER: String = "no_root_manager"
        public const val CODE_NOT_INSTALLED: String = "module_not_installed"

        internal const val EXIT_NO_STAGED_ZIP = 40
        internal const val EXIT_HASH_MISMATCH = 41
        internal const val EXIT_NO_MANAGER = 42
        internal const val EXIT_NOT_INSTALLED = 43

        internal const val INSTALL_TIMEOUT_MS = 120_000L
        internal const val REMOVE_TIMEOUT_MS = 30_000L

        /** The longest provider output that is kept. The end of the output holds the error. */
        internal const val MAX_OUTPUT_CHARS = 4_000

        private val SHA256 = Regex("[0-9a-f]{64}")

        private const val ZIP = RootModuleFiles.STAGED_ZIP
        private const val ID = RootModuleFiles.MODULE_ID
        private const val ACTIVE = "/data/adb/modules/$ID"

        /**
         * Finds the root manager command. KernelSU and APatch put their tool in /data/adb; Magisk
         * is on the root PATH. The first one found wins: KernelSU and APatch also ship a `magisk`
         * shim for some tools, so they come first.
         */
        internal val FIND_MANAGER = """
            |MGR=
            |if [ -x /data/adb/ksud ]; then MGR=ksud; KSUD=/data/adb/ksud
            |elif [ -x /data/adb/apd ]; then MGR=apd; APD=/data/adb/apd
            |elif command -v ksud >/dev/null 2>&1; then MGR=ksud; KSUD=ksud
            |elif command -v apd >/dev/null 2>&1; then MGR=apd; APD=apd
            |elif command -v magisk >/dev/null 2>&1; then MGR=magisk
            |fi
            |[ -n "${'$'}MGR" ] || exit $EXIT_NO_MANAGER
            |""".trimMargin()

        /** Checks the staged zip as root, then installs it with the root manager. */
        internal fun installScript(sha: String): String {
            require(SHA256.matches(sha)) { "Not a sha256." }
            return """
                |[ -f $ZIP ] || exit $EXIT_NO_STAGED_ZIP
                |[ "${'$'}(sha256sum < $ZIP | cut -d ' ' -f 1)" = "$sha" ] || exit $EXIT_HASH_MISMATCH
                |$FIND_MANAGER
                |case "${'$'}MGR" in
                |  ksud) "${'$'}KSUD" module install $ZIP 2>&1 ;;
                |  apd) "${'$'}APD" module install $ZIP 2>&1 ;;
                |  magisk) magisk --install-module $ZIP 2>&1 ;;
                |esac
                |""".trimMargin()
        }

        /** Marks only the NightJar module for removal at the next boot. */
        internal val SCRIPT_REMOVE: String = """
            |[ -d $ACTIVE ] || [ -d /data/adb/modules_update/$ID ] || exit $EXIT_NOT_INSTALLED
            |$FIND_MANAGER
            |case "${'$'}MGR" in
            |  ksud) "${'$'}KSUD" module uninstall $ID 2>&1 ;;
            |  apd) "${'$'}APD" module uninstall $ID 2>&1 ;;
            |  magisk) for D in $ACTIVE /data/adb/modules_update/$ID; do [ -d "${'$'}D" ] && touch "${'$'}D/remove" 2>&1; done; [ ! -d $ACTIVE ] || [ -f $ACTIVE/remove ] ;;
            |esac
            |""".trimMargin()

        internal fun bounded(output: String): String =
            if (output.length <= MAX_OUTPUT_CHARS) output else output.takeLast(MAX_OUTPUT_CHARS)
    }
}
