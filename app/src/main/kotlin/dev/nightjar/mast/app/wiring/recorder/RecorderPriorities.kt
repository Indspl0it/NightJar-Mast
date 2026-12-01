package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.runtime.RowPriority
import dev.nightjar.mast.store.api.BatchingWriter

/**
 * Maps the recorder priority classes to the classes of the store's batching writer and back. The
 * two lists have the same classes in the same order: an overflow drops [RowPriority.SAMPLE] rows
 * first and [RowPriority.EVENT] rows last.
 */
internal object RecorderPriorities {

    fun toStore(priority: RowPriority): BatchingWriter.Priority = when (priority) {
        RowPriority.SAMPLE -> BatchingWriter.Priority.SAMPLE
        RowPriority.NEIGHBOUR -> BatchingWriter.Priority.NEIGHBOUR
        RowPriority.LOCATION -> BatchingWriter.Priority.LOCATION
        RowPriority.EVENT -> BatchingWriter.Priority.EVENT
    }

    fun fromStore(priority: BatchingWriter.Priority): RowPriority = when (priority) {
        BatchingWriter.Priority.SAMPLE -> RowPriority.SAMPLE
        BatchingWriter.Priority.NEIGHBOUR -> RowPriority.NEIGHBOUR
        BatchingWriter.Priority.LOCATION -> RowPriority.LOCATION
        BatchingWriter.Priority.EVENT -> RowPriority.EVENT
    }
}
