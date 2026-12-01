package dev.nightjar.mast.app.wiring.alerts

import android.content.SharedPreferences
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.alerts.system.SelfAlertKind
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.settings.notifications.SelfAlertPrefs
import dev.nightjar.mast.ui.settings.notifications.SelfAlertSwitches
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * The two switches for the alerts about NightJar itself, stored in one preferences file.
 *
 * It is the one source of both sides: the Notifications screen reads and writes it as
 * [SelfAlertSwitches], and the system notices read it as [SelfAlertGate] before they post. Reads are
 * synchronous and cheap, because the file is in memory after the first read. Both switches are on
 * until the user turns one off. A file that cannot be read keeps both on, so an alert is never lost
 * to a storage fault.
 *
 * @param preferences the preferences file. It is read lazily.
 * @param io the context of writes. A write waits for the disk, so the switch is stored when the call returns.
 */
class SharedSelfAlertSwitches(
    private val preferences: Lazy<SharedPreferences?>,
    private val io: CoroutineContext,
) : SelfAlertSwitches, SelfAlertGate {

    override val prefs: Flow<SelfAlertPrefs> = callbackFlow {
        val file = preferences.value
        trySend(read(file))
        // The listener is a local that the flow holds until it closes: the preferences keep only a weak reference.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read(file)) }
        file?.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { file?.unregisterOnSharedPreferenceChangeListener(listener) }
    }
        // The first read can wait for the file load; it never runs on the collector's (main) thread.
        .flowOn(io)
        .distinctUntilChanged()

    override suspend fun setProtectionChanges(on: Boolean) = write(KEY_PROTECTION, on)

    override suspend fun setMonitoringProblems(on: Boolean) = write(KEY_MONITORING, on)

    override fun allows(kind: SelfAlertKind): Boolean {
        val current = read(preferences.value)
        return when (kind) {
            SelfAlertKind.PROTECTION_CHANGES -> current.protectionChanges
            SelfAlertKind.MONITORING_PROBLEMS -> current.monitoringProblems
        }
    }

    private suspend fun write(key: String, on: Boolean) {
        withContext(io) {
            val file = preferences.value ?: return@withContext
            // A write that fails leaves the old switch, and the screen reads the old switch back.
            val stored = runCatching { file.edit().putBoolean(key, on).commit() }.getOrDefault(false)
            if (!stored) NjLog.w(LOG_TAG, "The self alert switch $key was not stored.")
        }
    }

    private fun read(file: SharedPreferences?): SelfAlertPrefs = SelfAlertPrefs(
        protectionChanges = runCatching { file?.getBoolean(KEY_PROTECTION, true) }.getOrNull() ?: true,
        monitoringProblems = runCatching { file?.getBoolean(KEY_MONITORING, true) }.getOrNull() ?: true,
    )

    companion object {
        /** The preferences file name. */
        const val FILE: String = "nightjar_self_alerts"
        private const val KEY_PROTECTION = "protection_changes"
        private const val KEY_MONITORING = "monitoring_problems"
        private const val LOG_TAG = "NightJarAlerts"
    }
}
