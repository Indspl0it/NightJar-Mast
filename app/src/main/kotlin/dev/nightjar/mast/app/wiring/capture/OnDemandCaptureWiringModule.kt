package dev.nightjar.mast.app.wiring.capture

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.system.SystemNotices
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.recorder.capture.CaptureNotice
import dev.nightjar.mast.recorder.capture.ResearchModeFlag
import dev.nightjar.mast.research.home.ResearchModeStore
import kotlinx.coroutines.CoroutineScope
import javax.inject.Singleton

/**
 * Fills the two optional bindings of the recorder's on-demand capture: research mode comes from
 * the switch of the Research screen, and the capture notice is the research capture notice of the
 * alerts module.
 */
@Module
@InstallIn(SingletonComponent::class)
object OnDemandCaptureWiringModule {

    @Provides
    @Singleton
    fun researchModeFlag(
        store: ResearchModeStore,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): ResearchModeFlag =
        StoreResearchModeFlag(enabled = { store.enabled }, scope = scope, resume = resume)

    @Provides
    @Singleton
    fun captureNotice(notices: SystemNotices): CaptureNotice =
        ResearchCaptureNotice(post = { notices.post(it) }, cancel = { notices.cancel(it) })
}
