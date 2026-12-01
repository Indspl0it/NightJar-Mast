package dev.nightjar.mast.app.wiring.research

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.recorder3.StoreSliceStore
import dev.nightjar.mast.recorder.slice.OnDemandBlock
import dev.nightjar.mast.recorder.slice.QmdlSliceWriter
import dev.nightjar.mast.recorder.slice.SliceKeys
import dev.nightjar.mast.research.livelog.data.CaptureSlicer
import dev.nightjar.mast.research.livelog.data.SliceFailure
import dev.nightjar.mast.store.api.RawDao
import kotlinx.coroutines.flow.first
import javax.inject.Singleton

/**
 * Binds "Save last 5 minutes" of the live console to the QMDL slice writer of the recorder. The
 * slice is a window of the bridge raw data ring, ending now, in an encrypted slice file.
 */
@Module
@InstallIn(SingletonComponent::class)
object CaptureSliceWiringModule {

    /** The message reason for what stops the writer from starting a slice. */
    internal fun failureOf(block: OnDemandBlock?): SliceFailure = when (block) {
        OnDemandBlock.NOT_RUNNING -> SliceFailure.RECORDER_OFF
        OnDemandBlock.RAW_LOG_UNAVAILABLE -> SliceFailure.RAW_LOG_UNAVAILABLE
        OnDemandBlock.BUSY -> SliceFailure.BUSY
        OnDemandBlock.NO_PORTS, null -> SliceFailure.NOT_STARTED
    }

    @Provides
    @Singleton
    fun captureSlicer(writer: QmdlSliceWriter, raw: RawDao): CaptureSlicer = OnDemandCaptureSlicer(
        // The slice ends 1 ms after now: only the past window is written.
        start = { lookBackMs -> writer.startOnDemand(lookBackMs = lookBackMs, maxDurationMs = 1L) },
        running = writer.onDemandRunning,
        bridgeFailures = { writer.stats().bridgeFailures },
        fileFailures = { writer.stats().fileFailures },
        storeFailures = { writer.stats().storeFailures },
        whyNotStarted = { failureOf(writer.onDemandBlock()) },
        onDemandSlices = {
            raw.observeSlices().first()
                .filter { it.reason == SliceKeys.REASON_ON_DEMAND }
                .map { StoreSliceStore.sliceRowOf(it) }
        },
    )
}
