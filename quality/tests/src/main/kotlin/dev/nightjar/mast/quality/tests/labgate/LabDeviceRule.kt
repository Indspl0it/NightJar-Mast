package dev.nightjar.mast.quality.tests.labgate

import dev.nightjar.mast.quality.levels.LabDeviceOnly
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Skips every `@LabDeviceOnly` test (on the method or on its class) unless [LabDeviceGate] says
 * Run. A skip is a JUnit assumption failure, so the report shows the test as skipped with the
 * reason, never as passed or failed. Tests without the annotation run as usual and never touch
 * the probe.
 *
 * Use it as the outermost rule, so no other rule sets up device state first:
 * `@get:Rule(order = Int.MIN_VALUE) val labGate = LabDeviceRule()`.
 */
class LabDeviceRule(
    private val probe: LabDeviceProbe = InstrumentationLabDeviceProbe(),
) : TestRule {
    override fun apply(base: Statement, description: Description): Statement {
        if (!isLabDeviceOnly(description)) return base
        return object : Statement() {
            override fun evaluate() {
                when (val decision = decide()) {
                    LabGateDecision.Run -> base.evaluate()
                    is LabGateDecision.Skip -> throw AssumptionViolatedException(decision.reason)
                }
            }
        }
    }

    private fun decide(): LabGateDecision {
        val marker = try {
            probe.markerText()
        } catch (_: Throwable) {
            null
        }
        val serial = try {
            probe.deviceSerial()
        } catch (_: Throwable) {
            null
        }
        val argument = try {
            probe.argument()
        } catch (_: Throwable) {
            null
        }
        return LabDeviceGate.decide(marker, serial, argument)
    }

    internal companion object {
        fun isLabDeviceOnly(description: Description): Boolean =
            description.getAnnotation(LabDeviceOnly::class.java) != null ||
                description.testClass?.isAnnotationPresent(LabDeviceOnly::class.java) == true
    }
}
