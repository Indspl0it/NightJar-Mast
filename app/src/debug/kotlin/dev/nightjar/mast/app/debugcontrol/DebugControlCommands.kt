package dev.nightjar.mast.app.debugcontrol

import dev.nightjar.mast.quality.overload.OverloadLoad
import dev.nightjar.mast.quality.overload.OverloadSwitch

/**
 * The commands of the app debug control and the checks of their arguments. Pure Kotlin, so unit
 * tests run it without a device.
 *
 * Every number comes in as text (`--extra name:s:value` of `content call`) and is checked against
 * a fixed range. A value that is missing, not a number or out of range refuses the call: the
 * control never guesses a default for a value that the caller gave.
 */
internal object DebugControlCommands {
    /** Counts the stored events of a time range by their emergency context flag. */
    const val EVENTS: String = "events"

    /** Publishes probe events. */
    const val PROBE: String = "probe"

    /** The run counters of the detection scheduler and the analyzer health notes. */
    const val SCHEDULER: String = "scheduler"

    /** Turns the busy analyzer on and publishes load events. */
    const val BUSY_ON: String = "busy_on"

    /** Turns the busy analyzer off and stops the load. */
    const val BUSY_OFF: String = "busy_off"

    /** Counts the data that the map screen draws from: samples, cells, towers, fixes and map boxes. */
    const val MAP: String = "map"

    /** Starts one run of the automatic map downloads now. */
    const val MAP_RUN: String = "map_run"

    /**
     * Stores or removes a device-wide user override through the policy engine, the same call as a
     * switch on the screen. The enforcement runtime then makes the change.
     */
    const val OVERRIDE: String = "override"

    /** Reads the current value of a feature with the observe() of its actions, which changes nothing. */
    const val READ: String = "read"

    /** The newest enforcement journal records of a feature. */
    const val JOURNAL: String = "journal"

    /** Starts a modem backup run, the same call as "Back up now" on the screen. */
    const val BACKUP_START: String = "backup_start"

    /** The state of the newest modem backup run in this process. */
    const val BACKUP_STATE: String = "backup_state"

    /**
     * Decodes a plain capture file that the shell put into the app folder `no_backup/replay_stage`
     * (extra `file`, a plain file name) through the bridge, counts the events, and deletes the
     * files that the decode made. The same path as an imported capture, without the picker.
     */
    const val CAPTURE_DECODE: String = "capture_decode"

    /** Opens the tower screen of the first tower of the map. */
    const val MAP_TOWER: String = "map_tower"

    val ALL: List<String> = listOf(
        EVENTS, PROBE, SCHEDULER, BUSY_ON, BUSY_OFF, MAP, MAP_RUN, MAP_TOWER,
        OVERRIDE, READ, JOURNAL, BACKUP_START, BACKUP_STATE, CAPTURE_DECODE,
    )

    const val EXTRA_FILE: String = "file"
    const val EXTRA_FEATURE: String = "feature"
    const val EXTRA_VALUE: String = "value"

    /** The value of [OVERRIDE] that removes the override, so the level applies again. */
    const val VALUE_CLEAR: String = "clear"

    /** The most journal records that one [JOURNAL] call returns. */
    const val MAX_JOURNAL_ROWS: Int = 10

    /** The most records that the journal call gives for a time window. */
    const val MAX_JOURNAL_WINDOW_ROWS: Int = 200

    private val FILE_NAME = Regex("[A-Za-z0-9_.-]{1,64}")

    /** [text] as the name of a staged capture file. */
    fun parseFileName(text: String?): Result<String> {
        if (text.isNullOrEmpty()) return refuse("$EXTRA_FILE is missing")
        if (!FILE_NAME.matches(text) || text.startsWith(".")) return refuse("$EXTRA_FILE is not a plain file name")
        return Result.success(text)
    }

    private val FEATURE_ID = Regex("[a-z][a-z0-9_]{0,63}")
    private val OVERRIDE_VALUES = setOf("on", "off", VALUE_CLEAR)

    const val EXTRA_FROM_MS: String = "fromMs"
    const val EXTRA_TO_MS: String = "toMs"
    const val EXTRA_COUNT: String = "count"
    const val EXTRA_SIM: String = "sim"
    const val EXTRA_CPU_MS: String = "cpuMs"
    const val EXTRA_DURATION_MS: String = "durationMs"
    const val EXTRA_RATE: String = "rate"

    /** The longest time range of one [EVENTS] call. */
    const val MAX_EVENT_RANGE_MS: Long = 60L * 60L * 1_000L

    /** The most events that one [EVENTS] call reads. */
    const val MAX_EVENT_ROWS: Int = 20_000

    private const val MAX_NUMBER_CHARS = 19

    /** The arguments of [EVENTS]. */
    data class EventRange(val fromMs: Long, val toMs: Long)

    /** The arguments of [PROBE]. */
    data class Probe(val sim: Int, val count: Int)

    /** The arguments of [BUSY_ON]. */
    data class BusyOn(val cpuMsPerEvent: Int, val durationMs: Long, val ratePerSecond: Int, val sim: Int)

    fun parseEventRange(fromMs: String?, toMs: String?): Result<EventRange> {
        val from = number(EXTRA_FROM_MS, fromMs, 0L..Long.MAX_VALUE).getOrElse { return Result.failure(it) }
        val to = number(EXTRA_TO_MS, toMs, 0L..Long.MAX_VALUE).getOrElse { return Result.failure(it) }
        if (to < from) return refuse("$EXTRA_TO_MS must not be before $EXTRA_FROM_MS")
        if (to - from > MAX_EVENT_RANGE_MS) return refuse("The range must be at most $MAX_EVENT_RANGE_MS ms")
        return Result.success(EventRange(from, to))
    }

    fun parseProbe(count: String?, sim: String?): Result<Probe> {
        val n = number(EXTRA_COUNT, count, 1L..OverloadLoad.MAX_BURST.toLong()).getOrElse { return Result.failure(it) }
        val slot = number(EXTRA_SIM, sim, 0L..OverloadLoad.MAX_SIM.toLong()).getOrElse { return Result.failure(it) }
        return Result.success(Probe(slot.toInt(), n.toInt()))
    }

    fun parseBusyOn(cpuMs: String?, durationMs: String?, rate: String?, sim: String?): Result<BusyOn> {
        val cpu = number(EXTRA_CPU_MS, cpuMs, 1L..OverloadSwitch.MAX_CPU_MS_PER_EVENT.toLong())
            .getOrElse { return Result.failure(it) }
        val duration = number(EXTRA_DURATION_MS, durationMs, 1L..OverloadSwitch.MAX_DURATION_MS)
            .getOrElse { return Result.failure(it) }
        val perSecond = number(EXTRA_RATE, rate, 1L..OverloadLoad.MAX_RATE_PER_SECOND.toLong())
            .getOrElse { return Result.failure(it) }
        val slot = number(EXTRA_SIM, sim, 0L..OverloadLoad.MAX_SIM.toLong()).getOrElse { return Result.failure(it) }
        return Result.success(BusyOn(cpu.toInt(), duration, perSecond.toInt(), slot.toInt()))
    }

    /** [text] as a feature ID: lower-case letters, digits and underscores, 64 characters at most. */
    fun parseFeature(text: String?): Result<String> {
        if (text.isNullOrEmpty()) return refuse("$EXTRA_FEATURE is missing")
        if (!FEATURE_ID.matches(text)) return refuse("$EXTRA_FEATURE is not a feature ID")
        return Result.success(text)
    }

    /** [text] as an override value: "on" or "off", or null for [VALUE_CLEAR]. Other values fail. */
    fun parseOverrideValue(text: String?): Result<String?> {
        if (text.isNullOrEmpty()) return refuse("$EXTRA_VALUE is missing")
        if (text !in OVERRIDE_VALUES) return refuse("$EXTRA_VALUE must be one of ${OVERRIDE_VALUES.joinToString()}")
        return Result.success(text.takeUnless { it == VALUE_CLEAR })
    }

    /** [text] as a whole number in [range]. Missing, malformed and out-of-range values fail. */
    fun number(name: String, text: String?, range: LongRange): Result<Long> {
        if (text.isNullOrEmpty()) return refuse("$name is missing")
        if (text.length > MAX_NUMBER_CHARS) return refuse("$name is too long")
        val value = text.toLongOrNull() ?: return refuse("$name is not a whole number")
        if (value !in range) return refuse("$name must be from ${range.first} to ${range.last}")
        return Result.success(value)
    }

    private fun <T> refuse(message: String): Result<T> = Result.failure(IllegalArgumentException(message))
}
