package dev.nightjar.mast.recorder.health

/**
 * Message counts of one class for at most one minute (a `modem_rates` row).
 *
 * @property tsMs the wall-clock start of the interval.
 * @property sim the SIM slot index, or -1 for modem-wide counts.
 * @property msgClass the message class, for example `meta_0xb0c0` or `f3_total`.
 * @property count how many messages of the class arrived in the interval.
 * @property bytes their total size, or 0 when the source does not give sizes.
 */
data class ModemRate(val tsMs: Long, val sim: Int, val msgClass: String, val count: Int, val bytes: Long)

/**
 * One modem restart (a `modem_restarts` row).
 *
 * @property tsMs the wall-clock time of the restart event.
 * @property reason a short text: subsystem, new state and whether a crash dump exists.
 * @property cellKey the serving cell key at the restart, or null when not known.
 * @property crashMarkerRef the bridge ring crash marker, or null when there is none.
 */
data class ModemRestart(val tsMs: Long, val reason: String, val cellKey: String?, val crashMarkerRef: Long?)

/** Why the recorder did not see the modem. The keys are the store's gap cause keys. */
enum class GapCauseKey(val key: String) {
    BRIDGE_DOWN("bridge_down"),
    APP_KILLED("app_killed"),
    REBOOT("reboot"),
    WRITER_OVERFLOW("writer_overflow"),
    MONITORING_OFF("monitoring_off"),

    /** The SIM had no service: the last serving sample must not stretch over it. */
    NO_SERVICE("no_service"),
}

/**
 * A time when NightJar could not see the modem (a `monitoring_gaps` row).
 *
 * @property startMs the wall-clock start. When the start is not known, it is the same as [endMs].
 * @property endMs the wall-clock end.
 * @property cause why there was no data.
 * @property startKnown false when the start is not known (a damaged heartbeat file).
 */
data class GapRecord(val startMs: Long, val endMs: Long, val cause: GapCauseKey, val startKnown: Boolean = true)

/** Where the modem health recorder writes. The app binds it to the store. */
interface ModemHealthWriter {
    /** Writes the `modem_rates` rows of one interval. */
    suspend fun writeRates(rows: List<ModemRate>)

    /** Writes one `modem_restarts` row. */
    suspend fun writeRestart(restart: ModemRestart)

    /** Writes one `monitoring_gaps` row. */
    suspend fun writeGap(gap: GapRecord)
}
