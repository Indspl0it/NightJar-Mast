package dev.nightjar.mast.enforcement.snapshot

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The changes that ran without a saved old value. A change whose old value cannot be read still
 * runs. The enforcement runtime notes each such change once, by feature ID, and [events] drives
 * one quiet notice for each. The newest notes replay to a collector that starts late, so a note
 * made before the notice task started is not lost.
 *
 * The Health count of such changes does not come from here: it comes from the journal, so it stays
 * true after a restart.
 *
 * Restore everything cannot put those settings back. NightJar never refuses a change for this.
 */
@Singleton
class UnsavedPriors @Inject constructor() {
    private val eventFlow = MutableSharedFlow<String>(
        replay = EVENT_BUFFER,
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The feature ID of each change that ran without a saved old value, newest notes replayed. */
    val events: SharedFlow<String> = eventFlow.asSharedFlow()

    /** Notes that the change of the feature [featureId] ran and its old value was not saved. It never blocks. */
    fun note(featureId: String) {
        eventFlow.tryEmit(featureId)
    }

    private companion object {
        const val EVENT_BUFFER: Int = 16
    }
}
