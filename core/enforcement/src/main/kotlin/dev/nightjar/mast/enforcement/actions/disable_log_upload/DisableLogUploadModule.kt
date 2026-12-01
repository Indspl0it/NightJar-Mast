package dev.nightjar.mast.enforcement.actions.disable_log_upload

import android.content.Context
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Singleton

/**
 * Adds [DisableLogUploadAction] to the action plug-ins. The privileged [LogUploadDevice] is
 * optional: the app binds it to the root path. The memory file is in the no-backup folder, so it
 * never leaves the phone in a backup.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DisableLogUploadModule {
    @BindsOptionalOf
    abstract fun logUploadDevice(): LogUploadDevice

    @BindsOptionalOf
    abstract fun logUploadInventory(): LogUploadInventorySource

    @Binds
    @IntoSet
    abstract fun action(action: DisableLogUploadAction): ActionPlugin

    companion object {
        private const val DIR = "actions"
        private const val FILE = "disable-log-upload.json"

        @Provides
        @Singleton
        fun memory(@ApplicationContext context: Context): LogUploadMemoryStore =
            FileLogUploadMemoryStore(File(File(context.noBackupFilesDir, DIR), FILE), Dispatchers.IO)
    }
}
