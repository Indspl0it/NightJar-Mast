package dev.nightjar.mast.quality.tests.labgate

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** Checks the gate with a fake probe. Runs on any device and changes nothing. */
@RunWith(AndroidJUnit4::class)
class LabDeviceRuleTest {
    private class FakeProbe(
        private val marker: String?,
        private val arg: String?,
        private val serial: String? = SERIAL,
        private val throws: Boolean = false,
    ) : LabDeviceProbe {
        var calls = 0

        override fun markerText(): String? {
            calls++
            if (throws) error("probe broken")
            return marker
        }

        override fun deviceSerial(): String? {
            calls++
            if (throws) error("probe broken")
            return serial
        }

        override fun argument(): String? {
            calls++
            if (throws) error("probe broken")
            return arg
        }
    }

    private class CountingStatement : Statement() {
        var runs = 0

        override fun evaluate() {
            runs++
        }
    }

    @LabDeviceOnly
    private class AnnotatedClass

    private class PlainClass

    private val labMethod: Description = Description.createTestDescription(
        PlainClass::class.java,
        "labMethod",
        LabDeviceOnly(),
    )
    private val labClassMethod: Description =
        Description.createTestDescription(AnnotatedClass::class.java, "anyMethod")
    private val plainMethod: Description =
        Description.createTestDescription(PlainClass::class.java, "plainMethod")

    /** Runs the rule. Returns the skip reason, or null when the test body ran. */
    private fun run(probe: LabDeviceProbe, description: Description, body: CountingStatement): String? =
        try {
            LabDeviceRule(probe).apply(body, description).evaluate()
            null
        } catch (skip: AssumptionViolatedException) {
            skip.message ?: ""
        }

    @Test
    fun aLabTestRunsOnlyWithTheMarkerOfThisDeviceAndTheFlag() {
        val body = CountingStatement()
        assertNull(run(FakeProbe(marker = "$SERIAL\n", arg = "true"), labMethod, body))
        assertEquals(1, body.runs)
    }

    @Test
    fun aLabTestIsSkippedWithoutTheMarkerOrWithAnEmptyOne() {
        listOf("", "  \n").forEach { marker ->
            val body = CountingStatement()
            val reason = run(FakeProbe(marker = marker, arg = "true"), labMethod, body)
            assertTrue(reason.orEmpty().contains(LabDeviceGate.MARKER_PATH))
            assertEquals(0, body.runs)
        }
    }

    @Test
    fun aMarkerOfAnotherDeviceSkipsAndNeverPrintsASerial() {
        val body = CountingStatement()
        val reason = run(FakeProbe(marker = OTHER_SERIAL, arg = "true"), labMethod, body).orEmpty()
        assertTrue(reason.contains("another device"))
        assertFalse(reason.contains(SERIAL))
        assertFalse(reason.contains(OTHER_SERIAL))
        assertEquals(0, body.runs)
    }

    @Test
    fun aMarkerWithMoreThanTheSerialSkips() {
        listOf("$SERIAL\n$OTHER_SERIAL", "$SERIAL\nlab", "x".repeat(LabDeviceGate.MAX_SERIAL_CHARS + 1)).forEach {
            val body = CountingStatement()
            assertTrue(run(FakeProbe(marker = it, arg = "true"), labMethod, body) != null)
            assertEquals(0, body.runs)
        }
    }

    @Test
    fun anUnknownSerialSkips() {
        listOf(null, "", "  ", "unknown").forEach { serial ->
            val body = CountingStatement()
            val reason = run(FakeProbe(marker = SERIAL, arg = "true", serial = serial), labMethod, body)
            assertTrue("serial '$serial'", reason.orEmpty().contains("ro.serialno"))
            assertEquals(0, body.runs)
        }
    }

    @Test
    fun aLabTestIsSkippedWithoutTheFlag() {
        listOf(null, "", "false", "1", "yes", "truee").forEach { arg ->
            val body = CountingStatement()
            val reason = run(FakeProbe(marker = SERIAL, arg = arg), labMethod, body)
            assertTrue("argument '$arg'", reason.orEmpty().contains(LabDeviceGate.ARGUMENT_KEY))
            assertEquals("argument '$arg'", 0, body.runs)
        }
    }

    @Test
    fun theFlagIgnoresCaseAndOuterSpaces() {
        listOf("TRUE", " true ", "True").forEach { arg ->
            val body = CountingStatement()
            assertNull("argument '$arg'", run(FakeProbe(marker = SERIAL, arg = arg), labMethod, body))
            assertEquals(1, body.runs)
        }
    }

    @Test
    fun anUnknownMarkerOrABrokenProbeSkips() {
        val unknown = CountingStatement()
        assertTrue(run(FakeProbe(marker = null, arg = "true"), labMethod, unknown) != null)
        assertEquals(0, unknown.runs)

        val broken = CountingStatement()
        assertTrue(run(FakeProbe(marker = SERIAL, arg = "true", throws = true), labMethod, broken) != null)
        assertEquals(0, broken.runs)
    }

    @Test
    fun theClassAnnotationAlsoGates() {
        val body = CountingStatement()
        assertTrue(run(FakeProbe(marker = "", arg = null), labClassMethod, body) != null)
        assertEquals(0, body.runs)
    }

    @Test
    fun aTestWithoutTheAnnotationAlwaysRunsAndNeverProbes() {
        val probe = FakeProbe(marker = "", arg = null)
        val body = CountingStatement()
        assertNull(run(probe, plainMethod, body))
        assertEquals(1, body.runs)
        assertEquals(0, probe.calls)
    }

    @Test
    fun theGateNeverRunsOnPartialKeys() {
        assertFalse(LabDeviceGate.decide(null, null, null) == LabGateDecision.Run)
        assertFalse(LabDeviceGate.decide(SERIAL, SERIAL, null) == LabGateDecision.Run)
        assertFalse(LabDeviceGate.decide(null, SERIAL, "true") == LabGateDecision.Run)
        assertFalse(LabDeviceGate.decide("", SERIAL, "true") == LabGateDecision.Run)
        assertFalse(LabDeviceGate.decide(SERIAL, null, "true") == LabGateDecision.Run)
        assertFalse(LabDeviceGate.decide(OTHER_SERIAL, SERIAL, "true") == LabGateDecision.Run)
        assertTrue(LabDeviceGate.decide(" $SERIAL \n", " $SERIAL\n", "true") == LabGateDecision.Run)
    }

    private companion object {
        // Synthetic serial numbers, never a real device.
        const val SERIAL = "LAB0000000001"
        const val OTHER_SERIAL = "LAB0000000002"
    }
}
