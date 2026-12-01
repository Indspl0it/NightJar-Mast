package dev.nightjar.mast.app.wiring.enforcement

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.bridge.runningDevice
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.enforcement.backup.BackupPartitionList
import javax.inject.Singleton

/**
 * Binds the port of the backup and restore guide.
 *
 * - [BackupPartitionList]: the backup partitions of the bundled signed profile that matches this
 *   phone. A profile that the user imports has no signature and is never used here.
 */
@Module
@InstallIn(SingletonComponent::class)
object EnforcementPortsModule {
    @Provides
    @Singleton
    fun backupPartitionList(@ApplicationContext context: Context): BackupPartitionList =
        ProfileBackupPartitions {
            val loader = DeviceProfileLoader.withBundledKey(AndroidAssetProfileSource(context.assets), ProfileLinter())
            ProfileMatcher.match(runningDevice(), loader.load().accepted)?.profile?.backupPartitions
        }
}
