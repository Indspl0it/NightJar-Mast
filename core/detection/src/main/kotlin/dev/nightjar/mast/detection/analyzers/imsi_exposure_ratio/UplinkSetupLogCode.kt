package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import java.util.Optional

/**
 * The modem log code of the uplink connection setup message on this device.
 *
 * It is chipset data: it comes from the chipset file of the phone's chipset family
 * (`uplink_setup_log.log_code`), never from analyzer code. The identity exposure analyzer takes it
 * as an optional binding. With no binding, or a null code (a family that has no such log), the
 * analyzer counts no log header as a connection setup and uses the radio connection lines only.
 */
fun interface UplinkSetupLogCode {
    /** The log code, or null when the chipset data does not know it. */
    fun logCode(): Int?

    companion object {
        /** The largest log code: log codes are 16-bit numbers. */
        const val MAX_LOG_CODE: Int = 0xFFFF

        /** The code of [source], or null when there is no binding, no code or a code out of range. */
        fun codeOf(source: Optional<UplinkSetupLogCode>): Int? =
            source.orElse(null)?.logCode()?.takeIf { it in 0..MAX_LOG_CODE }
    }
}
