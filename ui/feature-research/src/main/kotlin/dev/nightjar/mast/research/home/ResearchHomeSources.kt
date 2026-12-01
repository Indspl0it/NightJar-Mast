package dev.nightjar.mast.research.home

import dev.nightjar.mast.ui.design.chart.core.MessageRateData
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import javax.inject.Qualifier

/** Research mode: off by default. No research tool opens while it is off. */
interface ResearchModeStore {
    /** True while research mode is on. Emits the stored value, then every change. */
    val enabled: Flow<Boolean>

    suspend fun setEnabled(on: Boolean)
}

/**
 * The modem message rate for the Research home chart. The bridge health module binds it; until
 * then the chart says "Not available yet".
 */
interface ModemRateSource {
    /** The last 5 minutes, one bin per second. A bin with no data is null, never zero. */
    fun live(): Flow<MessageRateData>

    /** The last 24 hours, one bin per 15 minutes. A gap in monitoring is a null bin. */
    fun lastDay(): Flow<MessageRateData>
}

/** Marks the dispatcher for file work of the Research home. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ResearchIo
