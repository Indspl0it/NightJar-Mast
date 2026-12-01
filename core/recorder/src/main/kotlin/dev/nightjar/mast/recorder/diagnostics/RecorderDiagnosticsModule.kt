package dev.nightjar.mast.recorder.diagnostics

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Singleton

/**
 * Sets the battery A/B mode from adb in a debug build:
 *
 * `adb shell am broadcast -a dev.nightjar.mast.debug.RECORDER_AB_MODE --es mode OFF -p <package>`
 *
 * The mode is `FULL`, `NO_LOCATION` or `OFF`. Only a sender with the `DUMP` permission gets
 * through: the adb shell has it, and an installed app cannot get it. A release build never
 * registers the receiver. An unknown mode text changes nothing.
 */
internal class AbModeReceiver(
    private val toggle: RecorderAbToggle,
    private val scope: CoroutineScope,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val mode = parseMode(intent.getStringExtra(EXTRA_MODE)) ?: return
        val pending = goAsync()
        scope.launch {
            try {
                toggle.setMode(mode)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION: String = "dev.nightjar.mast.debug.RECORDER_AB_MODE"
        const val EXTRA_MODE: String = "mode"
    }
}

/** The mode for [text], ignoring case and outer space, or null when no mode matches. */
internal fun parseMode(text: String?): RecorderAbMode? {
    val wanted = text?.trim()?.uppercase(java.util.Locale.ROOT) ?: return null
    return RecorderAbMode.entries.firstOrNull { it.name == wanted }
}

/** Provides the battery A/B toggle. The recorder controller wiring consumes it. */
@Module
@InstallIn(SingletonComponent::class)
object RecorderDiagnosticsModule {
    @Provides
    @Singleton
    fun recorderAbToggle(
        @ApplicationContext context: Context,
        preferences: PreferenceStore,
    ): RecorderAbToggle {
        val debug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val toggle = RecorderAbToggle(preferences, debugBuild = debug)
        if (debug) register(context, toggle)
        return toggle
    }

    /** Registers the adb receiver for the life of the process. A failed registration only loses the adb switch. */
    private fun register(context: Context, toggle: RecorderAbToggle) {
        // The receiver lives as long as the process, so its scope does too. Debug builds only.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            context.registerReceiver(
                AbModeReceiver(toggle, scope),
                IntentFilter(AbModeReceiver.ACTION),
                Manifest.permission.DUMP,
                null,
                Context.RECEIVER_EXPORTED,
            )
        } catch (_: RuntimeException) {
            // No adb switch in this process; the stored mode still applies.
        }
    }
}
