package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import java.util.Optional

/**
 * The inner length of the modem log header of the uplink connection setup message on this device.
 *
 * It is device data: it comes from the selected device profile (`uplink_setup_length`) or, when the
 * profile has none, from the chipset family default (`uplink_setup_log.length`), never from analyzer
 * code. The identity exposure analyzer takes it as an optional binding. With no binding, or a null
 * length (a device whose data does not know it), the analyzer counts no log header as
 * a connection setup and uses the radio connection lines only, so it never guesses.
 */
fun interface UplinkSetupLength {
    /** The length, or null when the device data does not know it. */
    fun length(): Int?

    companion object {
        /** The length of [source], or null when there is no binding, no length or a length below 1. */
        fun lengthOf(source: Optional<UplinkSetupLength>): Int? =
            source.orElse(null)?.length()?.takeIf { it >= 1 }
    }
}
