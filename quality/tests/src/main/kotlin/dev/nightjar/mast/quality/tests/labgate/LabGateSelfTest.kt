package dev.nightjar.mast.quality.tests.labgate

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The gate with the real probe. On a device without a marker file that holds its own serial, or
 * in a run without `-Pnightjar.labDevice=true`, the report must show [onlyRunsOnALabDevice] as
 * skipped. On a lab device with both keys it runs and checks that the marker really names this
 * device. It changes nothing.
 */
@RunWith(AndroidJUnit4::class)
class LabGateSelfTest {
    private val probe = InstrumentationLabDeviceProbe()

    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule(probe)

    @Test
    @LabDeviceOnly
    fun onlyRunsOnALabDevice() {
        val serial = probe.deviceSerial()
        assertNotNull("the gate let the test run, so the serial must be known", serial)
        assertEquals(
            "the gate let the test run, so the marker must name this device",
            serial,
            probe.markerText()?.trim(),
        )
    }
}
