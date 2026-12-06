package dev.nightjar.mast.detection.analyzers.suci_weakness

import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The memory of the analyzer for one SIM.
 *
 * @property reportedNs the time of the null-scheme report of this SIM load on the elapsed clock, or
 *   [NONE]. A state that is only history ([ageBased]) holds an age here, not a time.
 * @property lastNs the time of the last event that the analyzer read, or [NONE]. The age of the
 *   report is measured to it.
 * @property ageBased true for a state that is only history (see [historyOnly]). Then [reportedNs] is
 *   how long before the last event the report was, in nanoseconds. [rebasedAt] turns the age into a
 *   time on the elapsed clock of the run that reads it. A state in use is never age based.
 */
internal data class SuciWeaknessState(
    val reportedNs: Long = NONE,
    val lastNs: Long = NONE,
    val ageBased: Boolean = false,
) {
    /** True when this SIM load already gave the null-scheme report (and it is not older than the window). */
    val nullReported: Boolean get() = reportedNs != NONE

    /** True when the report at [reportedNs] still holds back a repeat at [atNs]. */
    fun holdsBackAt(atNs: Long): Boolean =
        reportedNs != NONE && saturatingSub(atNs, reportedNs) in 0 until REPORT_WINDOW_NS

    /**
     * The part of this state that must outlive a lane reset and a restart of the phone: the report of
     * this SIM load, as the age of the report. It stops the same report from coming again after a
     * gap in the monitoring, after the bridge connects again (it reads the SIM again) and after a
     * restart of the phone. A report older than [REPORT_WINDOW_NS] holds nothing back and is dropped.
     * The age holds no time of the elapsed clock, so it stays valid after a restart of the phone.
     *
     * A state that is already history is returned as it is, so a second call gives the same bytes.
     */
    fun historyOnly(): SuciWeaknessState {
        if (ageBased) return SuciWeaknessState(reportedNs = reportedNs, ageBased = true)
        if (reportedNs == NONE || lastNs == NONE) return SuciWeaknessState()
        val age = saturatingSub(lastNs, reportedNs)
        return if (age in 0 until REPORT_WINDOW_NS) SuciWeaknessState(reportedNs = age, ageBased = true) else SuciWeaknessState()
    }

    /**
     * This state with its age turned into a time on the elapsed clock, where [atNs] is the time of
     * the first event after the history was read. The time of the gap is not counted: the window goes
     * on from where it stopped. A state that is not age based is returned as it is.
     */
    fun rebasedAt(atNs: Long): SuciWeaknessState {
        if (!ageBased) return this
        return SuciWeaknessState(reportedNs = if (reportedNs == NONE) NONE else saturatingSub(atNs, reportedNs))
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(ageBased)
            out.writeLong(reportedNs)
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        const val NONE: Long = Long.MIN_VALUE

        /**
         * A report holds back a repeat for this long on the elapsed clock: 24 hours. The row of a
         * SIM setting is one a day at most; a SIM change ends it at once.
         */
        const val REPORT_WINDOW_NS: Long = 24L * 60L * 60L * 1_000_000_000L

        // Version 6 holds the time of the report and the age flag instead of one flag.
        private const val VERSION = 6

        /**
         * The state in [bytes], or a new state when [bytes] is empty, from another version or broken.
         * A checkpoint of an older version starts a new state: at worst the null-scheme report of the
         * current SIM load comes one more time.
         */
        fun decode(bytes: ByteArray): SuciWeaknessState {
            if (bytes.isEmpty()) return SuciWeaknessState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return SuciWeaknessState()
                    val ageBased = input.readBoolean()
                    val reported = input.readLong()
                    val last = input.readLong()
                    if (input.available() != 0) return SuciWeaknessState()
                    // An age is never negative and always shorter than the window.
                    if (ageBased && reported != NONE && reported !in 0 until REPORT_WINDOW_NS) return SuciWeaknessState()
                    SuciWeaknessState(reported, last, ageBased)
                }
            } catch (_: IOException) {
                SuciWeaknessState()
            }
        }
    }
}
