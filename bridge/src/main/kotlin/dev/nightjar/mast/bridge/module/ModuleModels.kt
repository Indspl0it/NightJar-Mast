package dev.nightjar.mast.bridge.module

import java.io.InputStream

/**
 * The boot module zip that ships inside the app.
 *
 * [sha256] is the build-time hash (the sidecar file next to the zip asset, see
 * [BundledModuleAssets]); [versionCode] and [versionName]
 * are the values the build wrote into the zip's `module.prop`. [open] opens the zip asset.
 */
public class BundledModule(
    public val sha256: String,
    public val versionCode: Long,
    public val versionName: String,
    public val open: () -> InputStream,
    /**
     * The `contentId` the build wrote into `module.prop`: one hash over every file of the module
     * except `module.prop`. Null for a zip from an older build.
     */
    public val contentId: String? = null,
) {
    /**
     * True when [installed] is older than this module: a lower version code, or the same version
     * code and another content id (scripts or bridge changed). A newer installed module is never
     * replaced. A zip without a content id compares by version code only.
     */
    public fun isNewerThan(installed: ModuleVersion): Boolean = when {
        installed.versionCode < versionCode -> true
        installed.versionCode > versionCode -> false
        else -> contentId != null && installed.contentId != contentId
    }
}

/** The `module.prop` values of an installed or pending module. */
public data class ModuleVersion(
    val versionCode: Long,
    val versionName: String,
    /** The `contentId` line of `module.prop`, or null when the module has none (an older build). */
    val contentId: String? = null,
)

/** What the root provider folders hold for the NightJar module. */
public data class ModuleFolders(
    /** The active module, or null when `modules/nightjar_mast/module.prop` is absent or not valid. */
    val active: ModuleVersion?,
    /** The module that the provider installs at the next boot (`modules_update`), or null. */
    val pending: ModuleVersion?,
    /** True when the active module is marked for removal at the next boot. */
    val removeMarked: Boolean,
    /** True when the user turned the module off in the root manager. */
    val disabled: Boolean,
)

/** The module state that Health shows. */
public sealed interface ModuleState {
    /** No module is installed or pending. Health offers Install. */
    public data object NotInstalled : ModuleState

    /** The module is installed and runs. [updateAvailable] is true when the app has a newer module. */
    public data class Active(val version: ModuleVersion, val updateAvailable: Boolean) : ModuleState

    /** The module is installed but the user turned it off in the root manager. */
    public data class Disabled(val version: ModuleVersion) : ModuleState

    /** An install or update is done; it takes effect after a restart. Health shows "Restart to finish". */
    public data class RestartToFinish(val version: ModuleVersion) : ModuleState

    /** The module is marked for removal. The uninstall restore runs at the next boot. */
    public data object RemovalPending : ModuleState

    /** Root or the provider folders cannot be read. Never shown as not installed. */
    public data object Unknown : ModuleState
}

/** The answer of the bridge to a module install or remove request. */
public sealed interface BridgeModuleResult {
    /** The provider command ran and exited with code 0. */
    public data object Done : BridgeModuleResult

    /**
     * The bridge refused before it ran the provider, for example a zip hash that does not match or a
     * bridge binary in the zip that is not the running bridge. [code] is a fixed error code.
     */
    public data class Refused(val code: String) : BridgeModuleResult

    /** The provider command failed. [output] is the provider output, cut to a bounded length. */
    public data class Failed(val output: String) : BridgeModuleResult

    /** The bridge does not answer, or does not know the request. */
    public data object Unavailable : BridgeModuleResult
}

/** The end of [ModuleInstaller.install]. */
public sealed interface InstallResult {
    /** The provider installed the module. Health shows "Restart to finish". */
    public data class RestartToFinish(val version: ModuleVersion) : InstallResult

    /** The zip in the app does not match its build-time hash. Nothing was staged. */
    public data object PackagedHashMismatch : InstallResult

    /** The bundled module is not newer than the installed or pending one. Nothing ran. */
    public data object AlreadyCurrent : InstallResult

    /** The zip could not be copied to the bridge staging folder. Nothing was installed. */
    public data class StagingFailed(val reason: String) : InstallResult

    /** The bridge refused the zip. Nothing was installed. */
    public data class Refused(val code: String) : InstallResult

    /** The provider command failed. [output] is shown to the user. */
    public data class ProviderFailed(val output: String) : InstallResult

    /** The bridge does not answer. Nothing was installed. */
    public data object BridgeUnavailable : InstallResult
}

/** The end of [ModuleInstaller.remove]. */
public sealed interface RemoveResult {
    /** The module is marked for removal. The uninstall restore runs at the next boot. */
    public data object RemovalPending : RemoveResult

    /** No module is installed. Nothing ran. */
    public data object NotInstalled : RemoveResult

    /** The bridge refused. [code] is a fixed error code. */
    public data class Refused(val code: String) : RemoveResult

    /** The provider command failed. [output] is shown to the user. */
    public data class ProviderFailed(val output: String) : RemoveResult

    /** The bridge does not answer, or the module state cannot be read. Nothing ran. */
    public data object BridgeUnavailable : RemoveResult
}
