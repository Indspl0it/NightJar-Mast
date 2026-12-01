package dev.nightjar.mast.app.wiring.bridge.research

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.store.prefs.ResearchModeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Provider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

/**
 * [ResearchModeState] is the single source of the research mode switch. It keeps the switch and
 * its enable time in one DataStore. Research mode starts off in each run of the app. The research
 * screens and the bridge push read it through [ResearchModeStore].
 */
@Module
@InstallIn(SingletonComponent::class)
object ResearchModeStateModule {
    /** One instance only: a DataStore file may have one owner in the process. */
    @Provides
    @Singleton
    fun researchModeState(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
    ): ResearchModeState = ResearchModeState.create(
        scope = scope,
        wallClockMillis = System::currentTimeMillis,
        filesDir = context.filesDir,
    )

    /** Removes the choice of the older settings file once, at app start. It is never taken over. */
    @Provides
    @IntoSet
    fun legacyMigrationTask(
        @ApplicationContext context: Context,
        state: Provider<ResearchModeState>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "research_mode_migration"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            // Built inside the scope, off the main thread: the file reads and the DataStore open.
            scope.launch {
                LegacyResearchModeMigration(
                    legacy = SharedPrefsLegacyResearchMode(context),
                ).run()
            }
        }
    }

    @Provides
    @Singleton
    fun researchModeStore(state: ResearchModeState): ResearchModeStore = StateBackedResearchModeStore(state)
}

/**
 * [ResearchModeStore] over [ResearchModeState]. Turning on can be refused (the user did not
 * authenticate, or the value was not saved): then [enabled] stays false, so a reader never sees a
 * mode that is not stored. Turning off needs no authentication.
 */
internal class StateBackedResearchModeStore(private val state: ResearchModeState) : ResearchModeStore {
    override val enabled: Flow<Boolean> = state.state.map { it.on }.distinctUntilChanged()

    override suspend fun setEnabled(on: Boolean) {
        if (on) state.enable() else state.disable()
    }
}

/** The older research mode choice: a boolean in a settings file. */
internal interface LegacyResearchMode {
    /** True when the older file holds the key (on or off). */
    suspend fun present(): Boolean

    /** Removes the key. */
    suspend fun clear()
}

/**
 * Removes the older research mode choice once. Research mode starts off in each run of the app, so
 * an older "on" is not taken over. The step does nothing on the next start.
 */
internal class LegacyResearchModeMigration(
    private val legacy: LegacyResearchMode,
) {
    suspend fun run() {
        if (!legacy.present()) return
        legacy.clear()
    }
}

internal class SharedPrefsLegacyResearchMode(private val context: Context) : LegacyResearchMode {
    private val file by lazy { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    override suspend fun present(): Boolean = withContext(Dispatchers.IO) { file.contains(KEY) }

    override suspend fun clear() {
        withContext(Dispatchers.IO) { file.edit().remove(KEY).commit() }
    }

    private companion object {
        const val FILE = "nightjar_settings"
        const val KEY = "research_mode_on"
    }
}
