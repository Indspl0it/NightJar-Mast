package dev.nightjar.mast.recorder.runtime

/**
 * The priority class of a queued recorder row, lowest first. When the store writer's queue is
 * full, it drops rows of a lower class first. The order is the same as the store writer's.
 */
enum class RowPriority {
    /** Serving-cell samples. Dropped first. */
    SAMPLE,

    /** Neighbour reports. */
    NEIGHBOUR,

    /** Location fixes. */
    LOCATION,

    /** Events. Dropped last. */
    EVENT,
}
