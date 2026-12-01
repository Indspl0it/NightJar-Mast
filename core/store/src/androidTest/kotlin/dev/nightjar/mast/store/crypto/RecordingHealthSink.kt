package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.api.StoreHealth

/** Test sink that keeps every health report in order. */
internal class RecordingHealthSink : StoreHealthSink {
    val reports = mutableListOf<Pair<StoreHealth.State, Throwable?>>()

    @Synchronized
    override fun report(state: StoreHealth.State, cause: Throwable?) {
        reports += state to cause
    }

    @Synchronized
    fun states(): List<StoreHealth.State> = reports.map { it.first }
}
