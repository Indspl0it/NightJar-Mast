package dev.nightjar.mast.app.wiring.logupload

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.bridge.BridgePackageEnable
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.uninstall.RevertMirroringLogUploadDevice
import dev.nightjar.mast.app.wiring.uninstall.ShellRevertMirror
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventorySource
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * Binds the disable log upload action to the phone: the root [LogUploadDevice] and the inventory
 * from the matched device profile ([ProfileLogUpload]). The profile is read at the first use of the
 * action, never while the graph is built.
 */
@Module
@InstallIn(SingletonComponent::class)
object LogUploadWiringModule {
    @Provides
    @Singleton
    fun logUploadDevice(mirror: ShellRevertMirror, packageEnable: BridgePackageEnable): LogUploadDevice =
        RevertMirroringLogUploadDevice(
            RootLogUploadDevice(BridgeLauncher.SuShell(), Dispatchers.IO, packageEnable),
            mirror,
        )

    @Provides
    @Singleton
    fun logUploadInventory(matched: MatchedDeviceProfile): LogUploadInventorySource =
        LogUploadInventorySource { ProfileLogUpload.of(matched.profile) }
}
