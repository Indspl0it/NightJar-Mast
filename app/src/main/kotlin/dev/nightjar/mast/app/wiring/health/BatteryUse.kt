package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog

/**
 * Reads how much battery the app used, from the battery statistics of Android.
 *
 * `dumpsys batterystats` lists the estimated power use of each app in mAh since the last full
 * charge, together with the battery capacity and the time on battery. The app has no permission to
 * read it, so the read runs through the root shell. The script only reads.
 */
internal object BatteryUseParser {
    private const val MS_PER_DAY = 24L * 60L * 60L * 1000L

    /** The shortest time on battery that gives a rate per day. A shorter time is only noise. */
    const val MIN_ON_BATTERY_MS: Long = 10L * 60L * 1000L

    private val POWER_SECTION = Regex("""Estimated power use \(mAh\):""")
    private val CAPACITY = Regex("""Capacity:\s*([0-9]+(?:\.[0-9]+)?)""")
    private val BATTERY_CAPACITY = Regex("""(?i)estimated battery capacity:\s*([0-9]+(?:\.[0-9]+)?)""")
    private val ON_BATTERY = Regex("""(?m)^\s*Time on battery:\s*([^(\r\n]+)""")
    private val DURATION_PART = Regex("""^([0-9]+)(ms|d|h|m|s)$""")

    /**
     * The tag that the statistics use for the app with the Android user ID [uid], for example
     * `u0a432`. Null for a system ID, which has no such tag.
     */
    fun uidTag(uid: Int): String? {
        if (uid < 0) return null
        val user = uid / PER_USER_RANGE
        val app = uid % PER_USER_RANGE
        if (app < FIRST_APP_UID) return null
        return "u${user}a${app - FIRST_APP_UID}"
    }

    /** Why a read gave no rate. The names go to the log, never to the screen. */
    enum class Failure { NO_POWER_SECTION, NO_CAPACITY, NO_TIME_ON_BATTERY, TOO_SHORT_ON_BATTERY, BAD_NUMBER }

    /** The result of reading a dump: a rate, or the reason there is none. */
    sealed interface Reading {
        data class Rate(val percentPerDay: Double) : Reading
        data class None(val why: Failure) : Reading
    }

    /**
     * The battery that the app with [uidTag] used, in percent of the battery per day, or null when
     * [dump] has no usable numbers (see [read]).
     */
    fun percentPerDay(dump: String, uidTag: String): Double? =
        (read(dump, uidTag) as? Reading.Rate)?.percentPerDay

    /**
     * Reads [dump], the output of `dumpsys batterystats --charged` or the same lines cut down to the
     * ones that this reader needs: `Time on battery:`, the `Estimated power use (mAh):` heading, its
     * `Capacity:` line and the `Uid <tag>:` line of the app. An app that the list leaves out used
     * less than the list shows, so it reads 0. A time on battery shorter than [MIN_ON_BATTERY_MS]
     * gives no rate.
     */
    fun read(dump: String, uidTag: String): Reading {
        val section = POWER_SECTION.find(dump) ?: return Reading.None(Failure.NO_POWER_SECTION)
        // The line under the power heading, else the battery capacity line from the dump head.
        val capacity = (CAPACITY.find(dump, section.range.last) ?: BATTERY_CAPACITY.find(dump))
            ?.groupValues?.get(1)?.toDoubleOrNull()
        if (capacity == null || capacity <= 0.0) return Reading.None(Failure.NO_CAPACITY)
        val onBattery = ON_BATTERY.find(dump)?.groupValues?.get(1)?.let(::durationMs)
            ?: return Reading.None(Failure.NO_TIME_ON_BATTERY)
        if (onBattery < MIN_ON_BATTERY_MS) return Reading.None(Failure.TOO_SHORT_ON_BATTERY)
        // Android writes `Uid u0a432: 3.4 ( cpu=3.4 )`; older text used `UID`.
        val uidLine = Regex("""(?mi)^\s*UID ${Regex.escape(uidTag)}:\s*([0-9]+(?:\.[0-9]+)?)""")
        val usedMah = uidLine.find(dump, section.range.last)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val percent = usedMah / capacity * 100.0 * (MS_PER_DAY.toDouble() / onBattery.toDouble())
        return if (percent.isFinite() && percent >= 0.0) Reading.Rate(percent) else Reading.None(Failure.BAD_NUMBER)
    }

    /** A duration such as `1d 2h 15m 0s 390ms` in milliseconds, or null when a part is not valid. */
    fun durationMs(text: String): Long? {
        val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var total = 0L
        for (part in parts) {
            val match = DURATION_PART.matchEntire(part) ?: return null
            val value = match.groupValues[1].toLongOrNull() ?: return null
            val unit = when (match.groupValues[2]) {
                "d" -> MS_PER_DAY
                "h" -> 3_600_000L
                "m" -> 60_000L
                "s" -> 1_000L
                else -> 1L
            }
            total += value * unit
        }
        return total
    }

    private const val PER_USER_RANGE = 100_000
    private const val FIRST_APP_UID = 10_000
}

/**
 * The battery use of the app in percent per day, from the root shell. Never throws: a shell that
 * is not root, a failed run or a dump in a format that this reader does not know gives null,
 * which the screen shows as not known. Each failure writes one log line with its reason.
 *
 * The read asks for `dumpsys batterystats --charged` (the time since the last full charge, a far
 * smaller dump than the full one) and cuts it in the shell to the few lines that the reader needs,
 * so the app never holds the whole dump in memory.
 *
 * @param shell The root shell.
 * @param uid The Android user ID of the app.
 */
class RootBatteryUse(private val shell: BridgeLauncher.RootShell, private val uid: Int) {

    /** The use now, or null. Blocks for the shell, at most [TIMEOUT_MS]. */
    fun percentPerDay(): Double? {
        val tag = BatteryUseParser.uidTag(uid)
        if (tag == null) {
            NjLog.w(TAG, "The battery use is not read: the app ID is a system ID.")
            return null
        }
        val result = try {
            shell.run(script(tag), TIMEOUT_MS)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The battery use is not read: the root shell failed (${e.javaClass.simpleName}).")
            return null
        }
        if (result.exitCode != 0) {
            NjLog.w(TAG, "The battery use is not read: the shell exit code is ${result.exitCode}.")
            return null
        }
        return when (val reading = BatteryUseParser.read(result.stdout, tag)) {
            is BatteryUseParser.Reading.Rate -> {
                NjLog.i(TAG, "The battery use is read.")
                reading.percentPerDay
            }
            is BatteryUseParser.Reading.None -> {
                NjLog.w(TAG, "The battery use is not read: ${reading.why} (${result.stdout.length} characters).")
                null
            }
        }
    }

    companion object {
        /** The longest time the dump may take. */
        const val TIMEOUT_MS: Long = 20_000L

        /** The most lines that the shell keeps from the dump. */
        const val MAX_LINES: Int = 400

        private const val TAG = "NightJarBattery"

        /** The script for the app with [tag]. It only reads. [tag] is `u<digits>a<digits>`. */
        internal fun script(tag: String): String =
            "dumpsys batterystats --charged 2>/dev/null | " +
                "grep -iE '^[[:space:]]*(Time on battery:|Estimated power use|Estimated battery capacity:|Capacity:|Uid $tag:)' | " +
                "head -n $MAX_LINES\n"
    }
}
