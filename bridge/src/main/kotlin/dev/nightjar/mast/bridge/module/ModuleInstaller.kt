package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import java.io.File
import java.io.IOException

/**
 * One-tap install, update and removal of the boot module from Health.
 *
 * Install and update use the same verified path:
 *
 * 1. Copy the zip asset to [workDir] and check it against [BundledModule.sha256]. A zip that does
 *    not match is never staged.
 * 2. Copy it as root to the bridge staging folder; the copy is checked against the same hash.
 * 3. Ask the bridge to install it. The bridge checks the zip hash that this app sends and the
 *    bridge binary inside the zip, then runs the provider command.
 * 4. Remove the staged zip and the local copy, also after a failure, so nothing is left half done.
 *
 * Remove asks the bridge to mark the module for removal; the module's uninstall restore runs at the
 * next boot.
 *
 * Every call blocks while root commands run: call it off the main thread. One call runs at a time.
 */
public class ModuleInstaller(
    private val bundled: BundledModule,
    private val files: ModuleFiles,
    private val bridge: ModuleBridge,
    /** A private app folder for the local zip copy, for example a folder in the cache directory. */
    private val workDir: File,
) {
    private val lock = Any()

    /** The module state for Health. Unknown when root or the provider folders cannot be read. */
    public fun state(): ModuleState = synchronized(lock) { stateOf(files.readFolders()) }

    /** Installs the bundled module, or updates an older one. */
    public fun install(): InstallResult = synchronized(lock) {
        val folders = files.readFolders()
        val current = folders?.pending ?: folders?.active
        if (current != null && !bundled.isNewerThan(current) && folders?.removeMarked != true) {
            return InstallResult.AlreadyCurrent
        }
        val local = File(workDir, LOCAL_ZIP)
        try {
            if (!copyBundled(local)) return InstallResult.PackagedHashMismatch
            files.stage(local, bundled.sha256)?.let { reason ->
                files.clearStaging()
                return InstallResult.StagingFailed(reason)
            }
            when (val answer = bridge.install(bundled.sha256)) {
                BridgeModuleResult.Done ->
                    InstallResult.RestartToFinish(
                        ModuleVersion(bundled.versionCode, bundled.versionName, bundled.contentId),
                    )
                is BridgeModuleResult.Refused -> InstallResult.Refused(answer.code)
                is BridgeModuleResult.Failed -> InstallResult.ProviderFailed(boundOutput(answer.output))
                BridgeModuleResult.Unavailable -> InstallResult.BridgeUnavailable
            }.also { files.clearStaging() }
        } finally {
            local.delete()
        }
    }

    /** Marks the installed module for removal. The user confirms in the UI before this call. */
    public fun remove(): RemoveResult = synchronized(lock) {
        val folders = files.readFolders() ?: return RemoveResult.BridgeUnavailable
        if (folders.active == null && folders.pending == null) return RemoveResult.NotInstalled
        if (folders.removeMarked && folders.pending == null) return RemoveResult.RemovalPending
        when (val answer = bridge.remove()) {
            BridgeModuleResult.Done -> RemoveResult.RemovalPending
            is BridgeModuleResult.Refused -> RemoveResult.Refused(answer.code)
            is BridgeModuleResult.Failed -> RemoveResult.ProviderFailed(boundOutput(answer.output))
            BridgeModuleResult.Unavailable -> RemoveResult.BridgeUnavailable
        }
    }

    private fun stateOf(folders: ModuleFolders?): ModuleState {
        if (folders == null) return ModuleState.Unknown
        val pending = folders.pending
        val active = folders.active
        return when {
            pending != null -> ModuleState.RestartToFinish(pending)
            active == null -> ModuleState.NotInstalled
            folders.removeMarked -> ModuleState.RemovalPending
            folders.disabled -> ModuleState.Disabled(active)
            else -> ModuleState.Active(active, updateAvailable = bundled.isNewerThan(active))
        }
    }

    /** Copies the asset to [target] and checks its hash. False when the hash or the copy fails. */
    private fun copyBundled(target: File): Boolean {
        if (!SHA256.matches(bundled.sha256)) return false
        return try {
            if (!workDir.isDirectory && !workDir.mkdirs()) return false
            bundled.open().use { input -> target.outputStream().use { input.copyTo(it) } }
            BridgeLauncher.sha256(target) == bundled.sha256
        } catch (e: IOException) {
            false
        }
    }

    private companion object {
        const val LOCAL_ZIP = "nightjar-mast.zip"
        const val MAX_OUTPUT_CHARS = 4_000
        val SHA256 = Regex("[0-9a-f]{64}")

        /** Keeps the provider output readable: no control characters except line breaks, bounded. */
        fun boundOutput(output: String): String {
            val clean = output.filter { it == '\n' || !it.isISOControl() }.trim()
            return if (clean.length <= MAX_OUTPUT_CHARS) clean else clean.takeLast(MAX_OUTPUT_CHARS)
        }
    }
}
