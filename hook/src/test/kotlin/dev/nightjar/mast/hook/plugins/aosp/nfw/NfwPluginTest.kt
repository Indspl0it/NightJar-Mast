package dev.nightjar.mast.hook.plugins.aosp.nfw

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.core.TEST_DEVICE
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for the system server's GNSS visibility control. */
class FakeVisibilityControl {
    val received = CopyOnWriteArrayList<List<Any?>>()

    fun reportNfwNotification(
        proxyAppPackageName: String?,
        protocolStack: Byte,
        otherProtocolStackName: String?,
        requestor: Byte,
        requestorId: String?,
        responseType: Byte,
        inEmergencyMode: Boolean,
        isCachedLocation: Boolean,
    ) {
        received += listOf(
            proxyAppPackageName, protocolStack, otherProtocolStackName, requestor,
            requestorId, responseType, inEmergencyMode, isCachedLocation,
        )
    }
}

class NfwPluginTest {

    private val h = Harness()
    private val events = LinkedBlockingQueue<NormalizedEvent>()
    private val attached = CopyOnWriteArrayList<String>()
    private val control = FakeVisibilityControl()

    private fun plugin(targetClass: String = FakeVisibilityControl::class.java.name) = NfwPlugin(
        targetClass = targetClass,
        attach = { attached += it },
        send = { events += it },
        elapsedNanos = { ELAPSED },
        wallMillis = { WALL },
    )

    private val target: Method = FakeVisibilityControl::class.java.declaredMethods.single { it.name == "reportNfwNotification" }

    private fun startInSystemServer() = h.start(plugin(), packageName = "android")

    private fun report(vararg args: Any?) {
        h.backend.invoke(target, control, arrayOf(*args)) { a ->
            control.reportNfwNotification(
                a[0] as String?, a[1] as Byte, a[2] as String?, a[3] as Byte,
                a[4] as String?, a[5] as Byte, a[6] as Boolean, a[7] as Boolean,
            )
        }
    }

    private fun request(): LocationRequest? = events.poll(1, TimeUnit.SECONDS)?.location_request

    @Test
    fun hooksTheNotificationHandlerInTheSystemServer() {
        startInSystemServer()

        assertThat(h.backend.installed.map { it.first }).containsExactly(target)
        assertThat(attached).containsExactly(NfwPlugin.ID)
    }

    @Test
    fun doesNotLoadInThePhoneProcess() {
        h.start(plugin())

        assertThat(h.backend.installed).isEmpty()
    }

    @Test
    fun carrierControlPlaneDeliveryIsSentWithinOneSecond() {
        startInSystemServer()

        report(null, CTRL_PLANE, null, CARRIER, "5550001234", PROVIDED, false, false)

        val event = events.poll(1, TimeUnit.SECONDS)
        assertThat(event).isNotNull()
        event!!
        assertThat(event.source).isEqualTo(Source.SOURCE_NFW)
        assertThat(event.backend).isEqualTo("hook")
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        assertThat(event.sim).isEqualTo(-1)
        assertThat(event.ts_elapsed_ns).isEqualTo(ELAPSED)
        assertThat(event.ts_wall_ms).isEqualTo(WALL)
        assertThat(event.location_request).isEqualTo(
            LocationRequest(
                protocol = LocationRequest.Protocol.PROTOCOL_CP_OTHER,
                requestor_type = LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER,
                requestor_masked = "******1234",
                emergency = false,
                responded = true,
                pre_security = false,
                in_emergency_mode = false,
                location_granularity = LocationRequest.LocationGranularity.LOCATION_GRANULARITY_GNSS,
                requestor_hash = null,
            ),
        )
    }

    @Test
    fun rejectedSuplRequestFromTheChipsetVendor() {
        startInSystemServer()

        report(null, SUPL, null, MODEM_VENDOR, "supl.example.org", REJECTED, false, false)

        val r = request()
        assertThat(r?.protocol).isEqualTo(LocationRequest.Protocol.PROTOCOL_SUPL_NI)
        assertThat(r?.requestor_type).isEqualTo(LocationRequest.RequestorType.REQUESTOR_TYPE_OEM)
        assertThat(r?.requestor_masked).isEqualTo("supl.example.org")
        assertThat(r?.responded).isFalse()
        assertThat(r?.location_granularity).isEqualTo(LocationRequest.LocationGranularity.LOCATION_GRANULARITY_NONE)
    }

    @Test
    fun emergencyDeliveryIsMarkedAsEmergency() {
        startInSystemServer()

        report(null, CTRL_PLANE, null, CARRIER, "", PROVIDED, true, true)

        val r = request()
        assertThat(r?.emergency).isTrue()
        assertThat(r?.in_emergency_mode).isTrue()
    }

    @Test
    fun proxyAppNamesTheRequestorWhenTheHalGivesNoId() {
        startInSystemServer()

        report("org.example.proxy", IMS, "ims-x", OTHER, null, NO_LOCATION, false, false)

        val r = request()
        assertThat(r?.requestor_masked).isEqualTo("org.example.proxy")
        assertThat(r?.protocol).isEqualTo(LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED)
        assertThat(r?.requestor_type).isEqualTo(LocationRequest.RequestorType.REQUESTOR_TYPE_UNSPECIFIED)
        assertThat(r?.responded).isFalse()
    }

    @Test
    fun stockHandlerGetsTheSameArguments() {
        startInSystemServer()

        report("org.example.proxy", SUPL, null, CARRIER, "5550001234", PROVIDED, false, true)

        assertThat(control.received).containsExactly(
            listOf<Any?>("org.example.proxy", SUPL, null, CARRIER, "5550001234", PROVIDED, false, true),
        )
        assertThat(request()).isNotNull()
    }

    @Test
    fun unexpectedArgumentTypesSendNothing() {
        startInSystemServer()
        val frameArgs = arrayOf<Any?>(null, "not a byte", null, CARRIER, null, PROVIDED, false, false)

        val result = h.backend.invoke(target, control, frameArgs) { "original ran" }

        assertThat(result).isEqualTo("original ran")
        assertThat(events.poll(300, TimeUnit.MILLISECONDS)).isNull()
        assertThat(h.reporter.of<HookReport.Failed>()).isEmpty()
    }

    @Test
    fun missingHandlerIsReportedAsUnresolved() {
        h.start(plugin("org.example.NoSuchClass"), packageName = "android")

        assertThat(h.backend.installed).isEmpty()
        assertThat(attached).isEmpty()
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.hookId }).containsExactly(NfwPlugin.ID)
    }

    @Test
    fun matchesFromAndroid14() {
        assertThat(plugin().matches(TEST_DEVICE, 33)).isFalse()
        assertThat(plugin().matches(TEST_DEVICE, 34)).isTrue()
        assertThat(plugin().matches(TEST_DEVICE, 36)).isTrue()
    }

    @Test
    fun maskKeepsTheLastFourDigitsOnly() {
        assertThat(NfwEvents.maskDigits("")).isEmpty()
        assertThat(NfwEvents.maskDigits("1234")).isEqualTo("1234")
        assertThat(NfwEvents.maskDigits("+1 555 000 1234")).isEqualTo("+* *** *** 1234")
        assertThat(NfwEvents.maskDigits("host-12345.example")).isEqualTo("host-*2345.example")
    }

    @Test
    fun longRequestorIsCut() {
        val events = NfwEvents({ -1L }, { 0L })
        val report = NfwReport(null, 0, null, 0, "x".repeat(400), 0, false, false)

        val event = events.event(report)

        assertThat(event.location_request?.requestor_masked).hasLength(NfwEvents.MAX_REQUESTOR)
        assertThat(event.ts_elapsed_ns).isEqualTo(0L)
    }

    private companion object {
        const val ELAPSED = 9_000_000_000L
        const val WALL = 1_700_000_000_000L
        const val CTRL_PLANE: Byte = 0
        const val SUPL: Byte = 1
        const val IMS: Byte = 10
        const val CARRIER: Byte = 0
        const val MODEM_VENDOR: Byte = 11
        const val OTHER: Byte = 100
        const val REJECTED: Byte = 0
        const val NO_LOCATION: Byte = 1
        const val PROVIDED: Byte = 2
    }
}
