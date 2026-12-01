package dev.nightjar.mast.context.gates

/** Time limits and sizes of the gates, the gate functions and the event history. */
object GateTiming {
    const val SECOND_NS: Long = 1_000_000_000L
    const val MINUTE_NS: Long = 60L * SECOND_NS

    /** The attach window: 2 minutes after boot, airplane mode off, SIM insert or modem restart. */
    const val ATTACH_WINDOW_NS: Long = 2L * MINUTE_NS

    /**
     * An attach that the context saw a little after the checked event still counts, because two
     * sources can report times that differ a little.
     */
    const val CLOCK_SKEW_NS: Long = 5L * SECOND_NS

    /** Both SIMs must lose 4G or 5G within 60 seconds of each other for a coverage hole. */
    const val COVERAGE_LOSS_PAIR_NS: Long = 60L * SECOND_NS

    /** The signal history before a loss that the coverage hole gate reads. */
    const val COVERAGE_HISTORY_NS: Long = 10L * MINUTE_NS

    /** A loss older than this before the checked event is not part of the checked event. */
    const val COVERAGE_LOSS_MAX_AGE_NS: Long = 10L * MINUTE_NS

    /** The mean signal before the loss must be below this value (LTE RSRP or NR SS-RSRP). */
    const val COVERAGE_RSRP_DBM: Int = -110

    /** The coverage hole gate needs at least this many signal samples per SIM. */
    const val COVERAGE_MIN_SAMPLES: Int = 3

    /** The other SIM must see the same behaviour within 5 minutes before or after. */
    const val WITNESS_WINDOW_NS: Long = 5L * MINUTE_NS

    /** Behaviour observations are kept this long for the second SIM witness. */
    const val WITNESS_MAX_AGE_NS: Long = 30L * MINUTE_NS

    /** At most this many behaviour observations are kept. */
    const val MAX_WITNESS_OBSERVATIONS: Int = 256

    /** At most this many tags of one finding are kept as behaviour observations. */
    const val MAX_TAGS_PER_FINDING: Int = 16

    /** The window of the "not a recent long disconnection" gate. */
    const val NOT_RECENT_DISCONNECT_MINUTES: Long = 10L

    /** The largest window in minutes that a gate function accepts. A longer window is unknown. */
    const val MAX_FUNCTION_MINUTES: Long = 7L * 24 * 60

    /** At most this many events of one type are kept per SIM. */
    const val MAX_EVENTS_PER_TYPE: Int = 256

    /** Events are kept for 24 hours. */
    const val HISTORY_MAX_AGE_NS: Long = 24L * 60 * MINUTE_NS

    /** At most this many monitoring gaps are kept per SIM. */
    const val MAX_GAPS: Int = 32
}
