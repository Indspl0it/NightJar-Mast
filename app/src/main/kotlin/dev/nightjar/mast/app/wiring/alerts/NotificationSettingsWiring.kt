package dev.nightjar.mast.app.wiring.alerts

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.mute.MuteRepository
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.alerts.settings.AlertTogglePrefs
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.ui.settings.notifications.AlertNotificationStore
import dev.nightjar.mast.ui.settings.notifications.MutedAnalyzer
import dev.nightjar.mast.ui.settings.notifications.MutedAnalyzerSource
import dev.nightjar.mast.ui.settings.notifications.NotificationPrefs
import dev.nightjar.mast.ui.settings.notifications.WorthALookMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The alert settings that the pipeline uses: the stored frequency and digest time of [base], with
 * the three verdict switches of the Notifications screen from [preferences].
 */
internal fun alertSettingsWithSwitches(base: Flow<AlertSettings>, preferences: PreferenceStore): Flow<AlertSettings> =
    combine(
        base,
        preferences.get(AlertTogglePrefs.LIKELY_ATTACK),
        preferences.get(AlertTogglePrefs.WORTH_A_LOOK),
        preferences.get(AlertTogglePrefs.BACK_TO_NORMAL),
    ) { settings, likely, worth, normal -> AlertTogglePrefs.apply(settings, likely, worth, normal) }
        .distinctUntilChanged()

/**
 * The switches of the Notifications screen in the app settings store, in the keys that the alert
 * pipeline reads ([AlertTogglePrefs]).
 */
class PreferenceAlertNotificationStore(private val preferences: PreferenceStore) : AlertNotificationStore {

    override val prefs: Flow<NotificationPrefs> = combine(
        preferences.get(AlertTogglePrefs.LIKELY_ATTACK),
        preferences.get(AlertTogglePrefs.WORTH_A_LOOK),
        preferences.get(AlertTogglePrefs.BACK_TO_NORMAL),
    ) { likely, worth, normal ->
        NotificationPrefs(likelyAttack = likely, worthALook = WorthALookMode.fromStored(worth), backToNormal = normal)
    }.distinctUntilChanged()

    override suspend fun setLikelyAttack(on: Boolean) = preferences.set(AlertTogglePrefs.LIKELY_ATTACK, on)

    override suspend fun setWorthALook(mode: WorthALookMode) {
        val stored = when (mode) {
            WorthALookMode.SILENT -> AlertTogglePrefs.WORTH_SILENT
            WorthALookMode.DIGEST -> AlertTogglePrefs.WORTH_DIGEST
        }
        preferences.set(AlertTogglePrefs.WORTH_A_LOOK, stored)
    }

    override suspend fun setBackToNormal(on: Boolean) = preferences.set(AlertTogglePrefs.BACK_TO_NORMAL, on)
}

/**
 * The muted checks of the Notifications screen, from the mute repository of the alerts module
 * that the alert pipeline uses.
 *
 * - One line per muted signal ID. Its end is the latest end of its mutes, or null when one of them
 *   lasts until the user removes it.
 * - Before the first read of the mute rows the list is empty, as the pipeline then mutes nothing.
 * - [unmute] removes every active mute of the signal ID.
 *
 * @param titleOf the name of a signal ID in the user's language.
 */
class MuteRepositorySource(
    private val repository: () -> MuteRepository,
    private val titleOf: (String) -> String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : MutedAnalyzerSource {

    // The list is built at each change and each time that a screen starts to collect it. A mute that
    // ended in between leaves at the next of these events: no timer runs.
    override val muted: Flow<List<MutedAnalyzer>> = flow {
        emitAll(repository().active.map { linesOf(it, nowMs(), titleOf) })
    }.distinctUntilChanged()

    override suspend fun unmute(analyzerId: String) {
        val mutes = repository()
        for (record in mutes.active.value.activeAt(nowMs()).filter { it.signalId == analyzerId }) {
            mutes.unmute(record.id)
        }
    }

    internal companion object {
        /** The lines of [active] at [nowMs]: one per signal ID, in the order of their first mute. */
        fun linesOf(active: ActiveMutes, nowMs: Long, titleOf: (String) -> String): List<MutedAnalyzer> =
            active.activeAt(nowMs).groupBy { it.signalId }.map { (signal, records) ->
                val forever = records.any { it.untilMs == null }
                MutedAnalyzer(
                    analyzerId = signal,
                    title = titleOf(signal),
                    untilMs = if (forever) null else records.mapNotNull { it.untilMs }.maxOrNull(),
                )
            }

        /**
         * The string resource name of the title of [signalId]: the analyzer part (before the first
         * dot), with dashes as underscores, then `_title`. For example `auth-failure-burst` gives
         * `auth_failure_burst_title`.
         */
        fun titleResourceName(signalId: String): String =
            signalId.substringBefore('.').replace('-', '_').lowercase() + "_title"

        /**
         * The string resource name of the alert title of an incident type signal ID, for example
         * `encryption_off` gives `alert_encryption_off_title`.
         */
        fun typeTitleResourceName(signalId: String): String = "alert_" + signalId.lowercase() + "_title"
    }
}

/** Binds the Notifications screen to the store and the mute repository of the alert pipeline. */
@Module
@InstallIn(SingletonComponent::class)
object NotificationSettingsWiringModule {

    @Provides
    @Singleton
    fun alertNotificationStore(preferences: PreferenceStore): AlertNotificationStore =
        PreferenceAlertNotificationStore(preferences)

    @Provides
    @Singleton
    fun mutedAnalyzerSource(
        @ApplicationContext context: Context,
        repository: Provider<MuteRepository>,
    ): MutedAnalyzerSource = MuteRepositorySource(repository::get, titleOf = { signal -> titleOf(context, signal) })

    /**
     * The name of [signal] from the app strings: the analyzer name, else the alert title of an incident
     * type (the Check screen mutes a check through the incident types of its family), else the signal
     * ID itself when neither exists.
     */
    private fun titleOf(context: Context, signal: String): String {
        val names = listOf(
            MuteRepositorySource.titleResourceName(signal),
            MuteRepositorySource.typeTitleResourceName(signal),
        )
        for (name in names) {
            @Suppress("DiscouragedApi")
            val id = context.resources.getIdentifier(name, "string", context.packageName)
            if (id != 0) return context.getString(id)
        }
        return signal
    }
}
