package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import java.io.File

/**
 * [ModuleFiles] through the root shell of the bridge launcher.
 *
 * Every script is fixed text built here from constants, a checked path and a checked sha256. No
 * other text reaches the shell.
 */
public class RootModuleFiles(
    private val shell: BridgeLauncher.RootShell,
    /** The path of a file as the root shell sees it. Tests on a non-Android host map it. */
    private val shellPath: (File) -> String = { it.absolutePath },
) : ModuleFiles {

    override fun stage(zip: File, sha256: String): String? {
        val path = shellPath(zip)
        if (!isSafePath(path)) return "unsafe zip path"
        if (!SHA256.matches(sha256)) return "not a sha256"
        val result = shell.run(stageScript(path, sha256), STAGE_TIMEOUT_MS)
        return when (result.exitCode) {
            0 -> null
            STAGE_COPY_FAILED -> "copy failed"
            STAGE_HASH_FAILED -> "staged copy does not match"
            STAGE_MOVE_FAILED -> "permission or move failed"
            -1 -> "root shell did not run"
            else -> "staging script exit ${result.exitCode}"
        }
    }

    override fun clearStaging(): Boolean = shell.run(SCRIPT_CLEAR, SHORT_TIMEOUT_MS).exitCode == 0

    override fun readFolders(): ModuleFolders? {
        val result = shell.run(SCRIPT_READ, SHORT_TIMEOUT_MS)
        if (result.exitCode != 0) return null
        return parseFolders(result.stdout)
    }

    public companion object {
        /** The bridge staging folder and the staged zip name, as the bridge expects them. */
        public const val STAGING_DIR: String = "${BridgeLauncher.DATA_DIR}/staging"
        public const val STAGED_ZIP: String = "$STAGING_DIR/nightjar-mast.zip"

        /** The module id and the provider folders. */
        public const val MODULE_ID: String = "nightjar_mast"
        internal const val ACTIVE_DIR = "/data/adb/modules/$MODULE_ID"
        internal const val PENDING_DIR = "/data/adb/modules_update/$MODULE_ID"

        internal const val SHORT_TIMEOUT_MS = 10_000L
        internal const val STAGE_TIMEOUT_MS = 30_000L

        /** Exit codes of the staging script. */
        internal const val STAGE_COPY_FAILED = 20
        internal const val STAGE_HASH_FAILED = 21
        internal const val STAGE_MOVE_FAILED = 22

        /** The longest version name that is kept. */
        internal const val MAX_VERSION_NAME_CHARS = 64

        private val SHA256 = Regex("[0-9a-f]{64}")

        /** An app file path: absolute, plain characters only, no `..`. */
        private val SAFE_PATH = Regex("/(?:[A-Za-z0-9._=~+-]+/)*[A-Za-z0-9._=~+-]+")

        private fun isSafePath(path: String): Boolean = SAFE_PATH.matches(path) && !path.contains("..")

        /** Copies the zip to a partial file, checks its hash, then moves it in place as 0600 root. */
        internal fun stageScript(sourcePath: String, sha: String): String {
            require(isSafePath(sourcePath)) { "Unsafe path." }
            require(SHA256.matches(sha)) { "Not a sha256." }
            return """
                |umask 077
                |mkdir -p $STAGING_DIR || exit $STAGE_COPY_FAILED
                |chmod 0700 $STAGING_DIR
                |rm -f $STAGED_ZIP.partial
                |cp '$sourcePath' $STAGED_ZIP.partial || { rm -f $STAGED_ZIP.partial; exit $STAGE_COPY_FAILED; }
                |[ "${'$'}(sha256sum < $STAGED_ZIP.partial | cut -d ' ' -f 1)" = "$sha" ] || { rm -f $STAGED_ZIP.partial; exit $STAGE_HASH_FAILED; }
                |chown 0:0 $STAGED_ZIP.partial && chmod 0600 $STAGED_ZIP.partial || { rm -f $STAGED_ZIP.partial; exit $STAGE_MOVE_FAILED; }
                |mv -f $STAGED_ZIP.partial $STAGED_ZIP || { rm -f $STAGED_ZIP.partial; exit $STAGE_MOVE_FAILED; }
                |""".trimMargin()
        }

        internal const val SCRIPT_CLEAR = "rm -f $STAGED_ZIP $STAGED_ZIP.partial\n"

        /** Prints `pending.*` and `active.*` lines from each `module.prop`, then the flag lines. */
        internal val SCRIPT_READ: String = """
            |[ -d /data/adb ] || exit 30
            |if [ -f $PENDING_DIR/module.prop ]; then echo pending.present=1; grep -E '^(version|versionCode|contentId)=' $PENDING_DIR/module.prop | head -n 6 | sed 's/^/pending./'; fi
            |if [ -f $ACTIVE_DIR/module.prop ]; then echo active.present=1; grep -E '^(version|versionCode|contentId)=' $ACTIVE_DIR/module.prop | head -n 6 | sed 's/^/active./'; fi
            |[ -f $ACTIVE_DIR/remove ] && echo remove=1
            |[ -f $ACTIVE_DIR/disable ] && echo disable=1
            |exit 0
            |""".trimMargin()

        /**
         * Parses the output of [SCRIPT_READ]. Returns null when a `module.prop` is present but has no
         * valid version code: the state is then unknown, never "not installed".
         */
        internal fun parseFolders(output: String): ModuleFolders? {
            val values = HashMap<String, String>()
            output.lineSequence().take(MAX_LINES).forEach { line ->
                val key = line.substringBefore('=', missingDelimiterValue = "")
                if (key.isNotEmpty() && key !in values) values[key] = line.substringAfter('=').trim()
            }
            val active = version(values, "active") ?: return null
            val pending = version(values, "pending") ?: return null
            return ModuleFolders(
                active = active.value,
                pending = pending.value,
                removeMarked = values["remove"] == "1",
                disabled = values["disable"] == "1",
            )
        }

        private const val MAX_LINES = 32

        private val CONTENT_ID = Regex("[0-9a-f]{64}")

        /** A wrapper so that "absent" (value null) differs from "present but not valid" (null wrapper). */
        private class Found(val value: ModuleVersion?)

        private fun version(values: Map<String, String>, prefix: String): Found? {
            if (values["$prefix.present"] != "1") return Found(null)
            val code = values["$prefix.versionCode"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val name = values["$prefix.version"].orEmpty()
                .filter { !it.isISOControl() }
                .take(MAX_VERSION_NAME_CHARS)
            val contentId = values["$prefix.contentId"].orEmpty().trim().lowercase()
                .takeIf { CONTENT_ID.matches(it) }
            return Found(ModuleVersion(code, name, contentId))
        }
    }
}
