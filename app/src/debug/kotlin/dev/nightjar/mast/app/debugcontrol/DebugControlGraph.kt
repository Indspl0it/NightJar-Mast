package dev.nightjar.mast.app.debugcontrol

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.detection.DetectionRuntime
import dev.nightjar.mast.app.wiring.research.BridgeCaptureEvents
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.quality.overload.OverloadLoad
import dev.nightjar.mast.quality.overload.OverloadSwitch
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupRunner
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Optional
import javax.inject.Singleton

/**
 * The services that the debug control reads. Debug source set only: a release build has neither
 * this entry point nor the control provider.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface DebugControlEntryPoint {
    fun policy(): PolicyStateRepository

    fun featureDescriptors(): Optional<FeatureDescriptorSource>

    fun actions(): Set<@JvmSuppressWildcards ActionPlugin>

    fun eventDao(): EventDao

    fun detection(): DetectionRuntime

    fun bus(): EventBus

    fun overloadLoad(): OverloadLoad

    fun overloadSession(): OverloadSession

    fun policyEngine(): PolicyEngineApi

    fun journalReader(): JournalReader

    fun modemBackupRunner(): ModemBackupRunner

    fun captureEvents(): BridgeCaptureEvents
}

/** Builds the debug-only overload objects. */
@Module
@InstallIn(SingletonComponent::class)
internal object DebugControlModule {

    @Provides
    @Singleton
    fun overloadLoad(bus: EventBus): OverloadLoad =
        OverloadLoad(bus, elapsedNs = SystemClock::elapsedRealtimeNanos, wallMs = System::currentTimeMillis)

    @Provides
    @Singleton
    fun overloadSession(switch: OverloadSwitch, load: OverloadLoad, bus: EventBus): OverloadSession =
        OverloadSession(switch, load, bus, controlScope(), System::currentTimeMillis)

    // One failed job never cancels the others; the control reports its own errors.
    private fun controlScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> })
}
