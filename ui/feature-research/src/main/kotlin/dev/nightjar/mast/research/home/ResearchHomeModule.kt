package dev.nightjar.mast.research.home

import androidx.compose.runtime.Composable
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchHome
import dev.nightjar.mast.research.nav.ResearchTool
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Inject

/** The Research home at the start of the nested graph. */
internal class ResearchHomeEntry @Inject constructor() : ResearchHome {
    @Composable
    override fun Content(tools: List<ResearchTool>, navigator: FeatureNavigator) {
        ResearchHomeRoute(tools = tools, navigator = navigator)
    }
}

/**
 * The Research home. The rate source, the exporter and the clock come from other modules. Until
 * a module binds them, the optional bindings are empty and the home says "Not available yet".
 * The app shell binds [ResearchModeStore] over the research mode state of the store module.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ResearchHomeModule {
    @Binds
    abstract fun home(entry: ResearchHomeEntry): ResearchHome

    @BindsOptionalOf
    abstract fun rates(): ModemRateSource

    @BindsOptionalOf
    abstract fun exporter(): Exporter

    @BindsOptionalOf
    abstract fun clock(): Clock

    companion object {
        @Provides
        @ResearchIo
        fun io(@IoDispatcher ioDispatcher: CoroutineDispatcher): CoroutineDispatcher = ioDispatcher
    }
}
