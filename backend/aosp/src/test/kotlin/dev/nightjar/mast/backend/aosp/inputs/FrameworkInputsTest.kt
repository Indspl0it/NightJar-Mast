package dev.nightjar.mast.backend.aosp.inputs

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameworkInputsTest {

    private var seq = 0L
    private val stamper = EventStamper(Source.SOURCE_FW, { ++seq }, { 5_000_000_000L }, { 1_000L })

    @Test
    fun everyCapabilityIsInTheCatalog() {
        listOf(
            FrameworkInputs.RADIO_POWER, FrameworkInputs.NETWORK_NAME, FrameworkInputs.ESIM_PROFILES,
            FrameworkInputs.FORWARDING, FrameworkInputs.IMS_REGISTRATION, FrameworkInputs.THROUGHPUT,
            FrameworkInputs.PACKAGE_PERMISSIONS, FrameworkInputs.IKE,
        ).forEach { assertTrue(it in CapabilityCatalog, "Not in the catalog: $it") }
    }

    @Test
    fun airplaneModeTurnsTheRadioOffOnTheDeviceSlot() {
        val event = FrameworkInputs.radioPowerEvent(stamper, airplaneMode = true)

        assertEquals(-1, event.sim)
        assertEquals(true, event.radio_power_changed?.airplane_mode)
        assertEquals(false, event.radio_power_changed?.radio_on)
    }

    @Test
    fun forwardingIndicatorIsUnconditionalForwardingOnItsSim() {
        val event = FrameworkInputs.forwardingEvent(stamper, slot = 1, active = true)

        assertEquals(1, event.sim)
        assertEquals(ForwardingState.Service.SERVICE_CFU, event.forwarding_state?.service)
        assertEquals(true, event.forwarding_state?.active)
    }

    @Test
    fun forwardingChangeWhileTheScreenIsOnIsMarkedAsMadeByTheUser() {
        val unknown = FrameworkInputs.forwardingEvent(stamper, slot = 0, active = true)
        val user = FrameworkInputs.forwardingEvent(stamper, slot = 0, active = true, userInitiated = true)

        assertEquals(ForwardingState.Trigger.TRIGGER_UNSPECIFIED, unknown.forwarding_state?.trigger)
        assertEquals(ForwardingState.Trigger.TRIGGER_USER, user.forwarding_state?.trigger)
    }

    @Test
    fun imsTechnologyMapsAndUnregisteredHasNoTechnology() {
        assertEquals(ImsStatus.Tech.TECH_IWLAN, FrameworkInputs.imsTech(FrameworkInputs.IMS_TECH_IWLAN))
        assertEquals(ImsStatus.Tech.TECH_NR, FrameworkInputs.imsTech(FrameworkInputs.IMS_TECH_NR))
        assertEquals(ImsStatus.Tech.TECH_UNSPECIFIED, FrameworkInputs.imsTech(FrameworkInputs.IMS_TECH_CROSS_SIM))
        val off = FrameworkInputs.imsEvent(stamper, 0, registered = false, registrationTechnology = FrameworkInputs.IMS_TECH_LTE)
        assertEquals(ImsStatus.Tech.TECH_NONE, off.ims_status?.tech)
        assertEquals(false, off.ims_status?.wifi_trusted)
    }

    @Test
    fun throughputNeedsTwoSamplesAndTraffic() {
        val meter = FrameworkInputs.ThroughputMeter()

        assertNull(meter.sample(1_000L, 0L, 0L))
        val window = meter.sample(1_000L + 625_000L, 1_250L, 5_000_000_000L)
        assertNull(meter.sample(1_000L + 625_000L, 1_250L, 10_000_000_000L))

        assertEquals(1_000, window?.dl_kbps)
        assertEquals(2, window?.ul_kbps)
        assertEquals(5_000, window?.window_ms)
    }

    @Test
    fun aCounterResetGivesNoWindow() {
        val meter = FrameworkInputs.ThroughputMeter()
        meter.sample(9_000L, 9_000L, 0L)

        assertNull(meter.sample(10L, 10L, 5_000_000_000L))
        assertEquals(16, meter.sample(10_010L, 10L, 10_000_000_000L)?.dl_kbps)
    }
}
