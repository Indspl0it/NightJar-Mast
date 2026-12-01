package dev.nightjar.mast.recorder.capture

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import dev.nightjar.mast.recorder.slice.QmdlSliceWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the on-demand capture to the recorder components. The app binds [ResearchModeFlag] and
 * [CaptureNotice]. Without the flag, research mode counts as off and no capture starts. Without
 * the notice, the capture runs and only the Research screen shows it.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class OnDemandCaptureModule {
    @BindsOptionalOf
    abstract fun researchModeFlag(): ResearchModeFlag

    @BindsOptionalOf
    abstract fun captureNotice(): CaptureNotice

    @Binds
    @IntoSet
    abstract fun onDemandCapture(capture: OnDemandCapture): RecorderComponent

    companion object {
        private val researchOff: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

        private val noNotice = object : CaptureNotice {
            override fun show(endsAtMs: Long) = Unit

            override fun hide() = Unit
        }

        @Provides
        @Singleton
        fun provideOnDemandCapture(
            writer: QmdlSliceWriter,
            research: Optional<ResearchModeFlag>,
            notice: Optional<CaptureNotice>,
            clock: Clock,
        ): OnDemandCapture = OnDemandCapture(
            slices = OnDemandSlices.of(writer),
            research = research.orElse(ResearchModeFlag { researchOff }),
            notice = notice.orElse(noNotice),
            clock = clock,
        )
    }
}
