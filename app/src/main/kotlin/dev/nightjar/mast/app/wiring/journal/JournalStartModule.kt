package dev.nightjar.mast.app.wiring.journal

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider

/**
 * Starts the enforcement journal start-up resolution at app start, before the recorder. It settles
 * the radio changes that a stop or a power loss interrupted. Until its first pass has read the
 * journal, the runtime refuses every new change.
 *
 * The resolver is taken as a [Provider], so it is built in [AppStartTask.start], after the early
 * steps.
 */
@Module
@InstallIn(SingletonComponent::class)
object JournalStartModule {
    @Provides
    @IntoSet
    fun journalResolverTask(
        resolver: Provider<JournalStartupResolver>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "journal_resolver"
        override val order: Int = AppStartOrder.JOURNAL_RESOLVER

        override fun start() {
            resolver.get().start(scope)
        }
    }
}
