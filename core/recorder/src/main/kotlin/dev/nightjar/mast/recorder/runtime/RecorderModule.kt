package dev.nightjar.mast.recorder.runtime

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.diagnostics.RecorderAbToggle
import java.io.File
import javax.inject.Singleton

/**
 * Binds the recorder runtime.
 *
 * Each recorder component contributes itself with an `@IntoSet` binding of [RecorderComponent].
 * The set can be empty. The health recorder binds the [MonitoringGapSink]. The app starts the
 * controller with [RecorderController.start] in its application scope.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RecorderModule {
    /** The recorder components. Empty until a component contributes to it. */
    @Multibinds
    abstract fun recorderComponents(): Set<RecorderComponent>

    companion object {
        /** The folder of the heartbeat, in the no-backup folder, so it never leaves the phone. */
        private const val HEARTBEAT_DIR = "recorder"

        @Provides
        @Singleton
        fun heartbeatStore(@ApplicationContext context: Context): HeartbeatStore =
            FileHeartbeatStore(File(context.noBackupFilesDir, HEARTBEAT_DIR))

        @Provides
        @Singleton
        fun bootIdSource(): BootIdSource = FileBootIdSource()

        /** The screen state. It follows the screen broadcasts for the life of the process. */
        @Provides
        @Singleton
        fun screenStateSource(@ApplicationContext context: Context): ScreenStateSource =
            AndroidScreenStateSource(context).also { it.start() }

        @Provides
        @Singleton
        fun recorderController(
            components: Set<@JvmSuppressWildcards RecorderComponent>,
            preferences: PreferenceStore,
            heartbeat: HeartbeatStore,
            bootIdSource: BootIdSource,
            gapSink: MonitoringGapSink,
            clock: Clock,
            abToggle: RecorderAbToggle,
            @ApplicationContext context: Context,
        ): RecorderController = RecorderController(
            components = abToggle.gate(components),
            monitoringOn = abToggle.monitoring(preferences.get(RecorderPrefs.MONITORING_ON)),
            heartbeat = heartbeat,
            bootIdSource = bootIdSource,
            gapSink = gapSink,
            clock = clock,
            exits = ActivityManagerExitSource(context),
            restartTriggers = RecorderRestartTriggers.of(context),
        )
    }
}
