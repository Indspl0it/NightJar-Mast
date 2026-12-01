package dev.nightjar.mast.quality.tests.labgate

/**
 * The two-key gate for tests that change device state. A `@LabDeviceOnly` test runs only when
 * both keys are present:
 * - the marker file [MARKER_PATH] on the device holds the serial number of that device
 *   (`ro.serialno`) as its only line. An operator creates it by hand on a lab device, never on
 *   a personal phone. Because the file names one device, a marker copied to another phone (or a
 *   backup restored there) does not open the gate on it;
 * - the run passes the instrumentation argument [ARGUMENT_KEY] with the value `true`. Gradle
 *   passes it for `-Pnightjar.labDevice=true`.
 *
 * Anything else skips the test: a missing key, an unreadable marker or serial, an empty marker,
 * a marker with more than one line, a marker that names another serial, or an argument that is
 * not exactly `true` (case and outer spaces ignored). Unknown never counts as a lab device. The
 * skip reasons never print a serial number.
 */
object LabDeviceGate {
    const val MARKER_PATH: String = "/data/local/tmp/nightjar-lab-device"
    const val ARGUMENT_KEY: String = "nightjar.labDevice"

    /** Longest serial number accepted in the marker. */
    const val MAX_SERIAL_CHARS: Int = 64

    /**
     * Decides from the keys. [markerText] is the marker file text, empty when the file is missing
     * or empty, and null when the check could not run. [deviceSerial] is `ro.serialno`, null when
     * it could not be read. [argument] is null when the run did not pass it.
     */
    fun decide(markerText: String?, deviceSerial: String?, argument: String?): LabGateDecision {
        val flagOn = argument?.trim()?.equals("true", ignoreCase = true) == true
        if (!flagOn) {
            return LabGateDecision.Skip(
                "Lab-device test skipped: the run has no $ARGUMENT_KEY=true argument " +
                    "(-Pnightjar.labDevice=true).",
            )
        }
        if (markerText == null) {
            return LabGateDecision.Skip("Lab-device test skipped: the marker file $MARKER_PATH could not be checked.")
        }
        val lines = markerText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) {
            return LabGateDecision.Skip(
                "Lab-device test skipped: the device has no marker file $MARKER_PATH, or it is empty.",
            )
        }
        val marked = lines.singleOrNull()
        if (marked == null || marked.length > MAX_SERIAL_CHARS) {
            return LabGateDecision.Skip(
                "Lab-device test skipped: the marker file $MARKER_PATH must hold only the device serial.",
            )
        }
        val serial = deviceSerial?.trim()
        if (serial.isNullOrEmpty() || serial.equals("unknown", ignoreCase = true)) {
            return LabGateDecision.Skip("Lab-device test skipped: the device serial (ro.serialno) is not known.")
        }
        if (marked != serial) {
            return LabGateDecision.Skip(
                "Lab-device test skipped: the marker file $MARKER_PATH names another device.",
            )
        }
        return LabGateDecision.Run
    }
}

/** Result of [LabDeviceGate.decide]. */
sealed interface LabGateDecision {
    /** Both keys are present. */
    data object Run : LabGateDecision

    /** At least one key is missing or unknown. [reason] goes into the skip report. */
    data class Skip(val reason: String) : LabGateDecision
}
